package com.hermitix.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.ExportTaskMapper;
import com.hermitix.domain.mapper.ExportViewMapper;
import com.hermitix.domain.mapper.SystemConfigMapper;
import com.hermitix.domain.model.ExportTask;
import com.hermitix.domain.model.SystemConfig;
import com.hermitix.net.AuthContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 资产导出服务（M6 F6.3；20 §5.1 POST /api/v1/admin/exports + GET /api/v1/admin/exports/{taskId}）。
 *
 * <p>设计约束逐条落地（需求文档系统管理模块「资产导出设计约束」）：
 * <ul>
 *   <li><b>导出三视图</b>：ASSETS 资产清单 / VERSIONS 版本历史 / LICENSES 授权台账；</li>
 *   <li><b>字段集与模板配置</b>：模板存 SystemConfig（键 export.template.{view}），
 *       <b>缺失显式失败不内置默认模板兜底</b>（反硬编码）；模板内 fixed_columns 为不可取消
 *       的核心列，optional_columns 为请求可选扩展列；</li>
 *   <li><b>权限边界</b>：导出严格按 project_id 过滤；授权台账视图含敏感授权信息，
 *       限项目管理员/系统管理员；</li>
 *   <li><b>大数据量治理</b>：流式写出 + 分批拉取（export.batch-size），不全量进内存；
 *       产物落临时目录（export.output-dir）；</li>
 *   <li><b>文件规范</b>：CSV + UTF-8 BOM + 首行字段名 + 字段转义 + 时间 UTC；</li>
 *   <li><b>任务化</b>：export_task 落任务行（RUNNING→DONE/FAILED），产物路径可查；</li>
 *   <li><b>审计</b>：每次导出记审计（操作人/项目/视图类型/行数）。</li>
 * </ul>
 */
public final class AssetExportService {

    private static final Logger LOG = LoggerFactory.getLogger(AssetExportService.class);

    /** 错误码（与 AdminService 同一契约字典）。 */
    public static final String ERR_FORBIDDEN = "1006";
    public static final String ERR_BAD_REQUEST = "2001";
    public static final String ERR_STORAGE = "5002";

    /** 导出视图码。 */
    public static final String VIEW_ASSETS = "ASSETS";
    public static final String VIEW_VERSIONS = "VERSIONS";
    public static final String VIEW_LICENSES = "LICENSES";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final TxTemplate tx;
    private final ProjectAuthz authz;
    private final ConfigLoader config;
    /** TASK-039：导出后台执行队列（异步化——创建即返回，进度可见）。 */
    private final com.hermitix.export.ExportQueue queue;
    private final Supplier<AuthService.AuditRecorder> auditRecorder;

    public AssetExportService(TxTemplate tx, ProjectAuthz authz, ConfigLoader config,
                            com.hermitix.export.ExportQueue queue,
                              Supplier<AuthService.AuditRecorder> auditRecorder) {
        this.tx = tx;
        this.authz = authz;
        this.config = config;
        this.queue = queue;
        this.auditRecorder = auditRecorder;
    }

    /** 导出领域异常（code + message）。 */
    public static final class ExportException extends RuntimeException {
        private final String code;

        public ExportException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /**
     * 发起导出（建任务 → 执行 → 落终态；产物落临时目录）。
     *
     * @param ctx          会话上下文（角色判定）
     * @param projectId    导出项目（严格按项目过滤）
     * @param viewType     视图码（ASSETS/VERSIONS/LICENSES）
     * @param templateKey  模板键（缺省 export.template.{view}；显式传入可导出其他模板）
     * @param optionalCols 请求启用的扩展列（可选；核心列恒在）
     */
    public Map<String, Object> createExport(AuthContext ctx, long projectId, String viewType,
                                            String templateKey, List<String> optionalCols) {
        String view = normalizeView(viewType);
        requireViewPermission(ctx, projectId, view);

        ExportTemplate template = loadTemplate(templateKey == null || templateKey.isBlank()
                ? "export.template." + view.toLowerCase(java.util.Locale.ROOT)
                : templateKey.trim());
        if (!template.view().equals(view)) {
            throw new ExportException(ERR_BAD_REQUEST,
                    "模板视图与请求视图不一致：模板=" + template.view() + " 请求=" + view);
        }
        List<String> columns = new ArrayList<>(template.fixedColumns());
        for (String col : template.optionalColumns()) {
            if (optionalCols != null && optionalCols.contains(col) && !columns.contains(col)) {
                columns.add(col);
            }
        }

        long userId = ctx.identity().userId();
        ExportTask task = new ExportTask();
        task.setProjectId(projectId);
        task.setUserId(userId);
        task.setViewType(view);
        task.setStatus("RUNNING");
        task.setRowCount(0);
        tx.inTxVoid(session -> session.getMapper(ExportTaskMapper.class).insert(task));

        // TASK-039：异步化——落 RUNNING 后立即返回任务句柄，实际写出在后台队列执行。
        // 设计依据：端侧详设 §3.9「导出任务化入下载队列（视图 F 可见进度）」；
        // 同步执行会让客户端永远看不到 RUNNING 中间态，且大项目导出阻塞请求线程。
        final long taskId = task.getId();
        final String viewFinal = view;
        final List<String> columnsFinal = List.copyOf(columns);
        try {
            queue.submit(new com.hermitix.export.ExportQueue.ExportJob() {
                @Override
                public long taskId() {
                    return taskId;
                }

                @Override
                public void run() {
                    executeExport(taskId, projectId, viewFinal, columnsFinal, userId);
                }
            });
        } catch (com.hermitix.export.ExportQueue.QueueFullException ex) {
            // 队列满：显式落 FAILED 并回传错误（不静默丢任务）
            tx.inTxVoid(session -> session.getMapper(ExportTaskMapper.class)
                    .markFailed(taskId, ex.getMessage()));
            throw new ExportException(ERR_BAD_REQUEST, ex.getMessage());
        }
        return exportTaskView(tx.inTx(session ->
                session.getMapper(ExportTaskMapper.class).selectById(taskId)));
    }

    /**
     * TASK-039：后台执行导出（写 CSV → 落 DONE/FAILED + 写审计）。
     *
     * <p>失败落态由本方法保证（不向上抛——后台线程无调用方可接收异常）。
     */
    private void executeExport(long taskId, long projectId, String view,
                               List<String> columns, long userId) {
        try {
            int rows = writeCsv(taskId, projectId, view, columns);
            tx.inTxVoid(session -> session.getMapper(ExportTaskMapper.class)
                    .markDone(taskId, rows, resolveOutputPath(taskId, view).toString()));
            tx.inTxVoid(session -> auditRecorder.get().record(session, userId, "ASSET_EXPORT",
                    "PROJECT", projectId, projectId,
                    "view=" + view + " rows=" + rows));
        } catch (RuntimeException ex) {
            String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            try {
                tx.inTxVoid(session -> session.getMapper(ExportTaskMapper.class)
                        .markFailed(taskId, msg));
            } catch (RuntimeException ignore) {
                LOG.warn("导出任务失败态落定失败: taskId={} err={}", taskId, ignore.toString());
            }
            LOG.warn("导出任务失败: taskId={} err={}", taskId, msg);
        }
    }

    /** 导出任务状态查询（任务化——客户端任务队列可见进度）。 */
    public Map<String, Object> exportStatus(AuthContext ctx, long taskId) {
        ExportTask task = tx.inTx(session ->
                session.getMapper(ExportTaskMapper.class).selectById(taskId));
        if (task == null) {
            throw new ExportException("4008", "导出任务不存在");
        }
        // 权限：项目管理员/系统管理员可见该项目任务；普通成员不可见（产物含盘点数据）
        if (!"SYS_ADMIN".equals(ctx.identity().globalRole())) {
            authz.requireProjectAdmin(ctx, task.getProjectId());
        }
        return exportTaskView(task);
    }

    /**
     * TASK-040：导出任务列表（队列视图数据源；20 §5.1 GET /api/v1/admin/exports）。
     *
     * <p>设计依据：端侧详设 §3.9「导出任务化入下载队列（视图 F 可见进度）」+ P6 传输队列
     *（视图 F 底部面板）——队列面板需要任务列表（含进行中项），不能只按 taskId 单查。
     *
     * <p>权限与 exportStatus 同口径（项目管理员/系统管理员可见该项目任务；普通成员 1006）。
     */
    public Map<String, Object> listExports(AuthContext ctx, long projectId, int page, int size) {
        if (!"SYS_ADMIN".equals(ctx.identity().globalRole())) {
            authz.requireProjectAdmin(ctx, projectId);
        }
        int safeSize = size <= 0 ? 20 : Math.min(size, 200);
        int safePage = Math.max(page, 1);
        return tx.inTx(session -> {
            java.util.List<ExportTask> tasks = session.getMapper(ExportTaskMapper.class)
                    .selectPageByProject(projectId, safeSize, (safePage - 1) * safeSize);
            long total = tasks.size();
            java.util.List<Map<String, Object>> items = new java.util.ArrayList<>();
            for (ExportTask task : tasks) {
                items.add(exportTaskView(task));
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("list", items);
            data.put("total", total);
            data.put("page", safePage);
            data.put("size", safeSize);
            return data;
        });
    }


    /**
     * 导出产物下载（M6 F6.3；20 §5.1 GET /api/v1/admin/exports/{taskId}/file）。
     *
     * <p>设计依据：端侧详设 §3.9 资产导出行「导出任务化入下载队列（视图 F 可见进度）」——
     * 任务状态可查但产物取不到，等于功能只做了一半；本端点补齐取回一环。
     *
     * <p>权限与 {@link #exportStatus} 同口径（项目管理员/系统管理员可见该项目任务，
     * 普通成员 1006——产物含盘点数据）。
     *
     * <p>返回 CSV 文件字节（UTF-8 BOM 已在写盘时加）；任务未完成/文件缺失显式失败。
     */
    public byte[] downloadExport(AuthContext ctx, long taskId) {
        ExportTask task = tx.inTx(session ->
                session.getMapper(ExportTaskMapper.class).selectById(taskId));
        if (task == null) {
            throw new ExportException("4008", "导出任务不存在");
        }
        if (!"SYS_ADMIN".equals(ctx.identity().globalRole())) {
            authz.requireProjectAdmin(ctx, task.getProjectId());
        }
        if (!"DONE".equals(task.getStatus())) {
            throw new ExportException(ERR_BAD_REQUEST,
                    "导出任务未完成（当前状态 " + task.getStatus() + "），暂不可下载");
        }
        String path = task.getFilePath();
        if (path == null || path.isBlank()) {
            throw new ExportException(ERR_BAD_REQUEST, "导出任务无产物文件路径");
        }
        java.nio.file.Path file = java.nio.file.Path.of(path);
        if (!java.nio.file.Files.exists(file) || !java.nio.file.Files.isReadable(file)) {
            // 产物已过期或被清理——显式失败，不返回空内容（避免客户端拿到坏文件）
            throw new ExportException("5002", "导出产物不可用（文件缺失或不可读）");
        }
        try {
            return java.nio.file.Files.readAllBytes(file);
        } catch (java.io.IOException ex) {
            throw new ExportException(ERR_STORAGE, "导出产物读取失败：" + ex.getMessage());
        }
    }

    /** 视图码归一（拒绝未知视图，不做静默兜底）。 */
    private static String normalizeView(String viewType) {
        if (viewType == null || viewType.isBlank()) {
            throw new ExportException(ERR_BAD_REQUEST, "view 必填（ASSETS/VERSIONS/LICENSES）");
        }
        String v = viewType.trim().toUpperCase(java.util.Locale.ROOT);
        if (!VIEW_ASSETS.equals(v) && !VIEW_VERSIONS.equals(v) && !VIEW_LICENSES.equals(v)) {
            throw new ExportException(ERR_BAD_REQUEST,
                    "未知导出视图：" + viewType + "（合法：ASSETS/VERSIONS/LICENSES）");
        }
        return v;
    }

    /** 视图权限：授权台账限管理员；其余视图项目成员及以上。 */
    private void requireViewPermission(AuthContext ctx, long projectId, String view) {
        if (VIEW_LICENSES.equals(view)) {
            // 授权台账含敏感授权信息——限项目管理员/系统管理员（端侧详设 §五 权限矩阵）
            authz.requireProjectAdmin(ctx, projectId);
            return;
        }
        authz.requireMemberOrSysAdmin(ctx, projectId);
    }

    /**
     * 模板装载：读 SystemConfig；<b>缺失显式失败，不内置默认模板兜底</b>。
     */
    private ExportTemplate loadTemplate(String templateKey) {
        String raw = tx.inTx(session -> {
            SystemConfig c = session.getMapper(SystemConfigMapper.class).selectByKey(templateKey);
            return c == null ? null : c.getValue();
        });
        if (raw == null || raw.isBlank()) {
            throw new ExportException(ERR_BAD_REQUEST,
                    "导出模板缺失：" + templateKey + "（模板存 SystemConfig，缺失显式失败，不内置兜底）");
        }
        try {
            JsonNode node = JSON.readTree(raw);
            List<String> fixed = new ArrayList<>();
            for (JsonNode n : node.path("fixed_columns")) {
                fixed.add(n.asText());
            }
            List<String> optional = new ArrayList<>();
            for (JsonNode n : node.path("optional_columns")) {
                optional.add(n.asText());
            }
            if (fixed.isEmpty()) {
                throw new ExportException(ERR_BAD_REQUEST,
                        "导出模板无固定核心列：" + templateKey);
            }
            return new ExportTemplate(node.path("view").asText(templateKey), fixed, optional);
        } catch (ExportException ex) {
            throw ex;
        } catch (Exception e) {
            throw new ExportException(ERR_BAD_REQUEST,
                    "导出模板解析失败：" + templateKey + "（" + e.getMessage() + "）");
        }
    }

    /**
     * TASK-039：进度回写（失败静默——进度是观测数据，不影响导出主流程）。
     *
     * <p>百分比按已写行数与批次规模估算（1~99）；完成态由 markDone 落 100。
     */
    private void updateProgress(long taskId, int written, String note) {
        int percent = Math.max(1, Math.min(99, written / 100));
        try {
            tx.inTxVoid(session -> session.getMapper(ExportTaskMapper.class)
                    .updateProgress(taskId, percent, note));
        } catch (RuntimeException ex) {
            LOG.warn("导出进度回写失败: taskId={} err={}", taskId, ex.toString());
        }
    }

    /** 写出 CSV（流式：分批拉取 + 逐行 flush）。 */
    private int writeCsv(long taskId, long projectId, String view, List<String> columns) {
        String outputDir = config.getString("export.output-dir");
        int batchSize = Math.max(1, config.getInt("export.batch-size"));
        Path out = resolveOutputPath(taskId, view);
        try {
            // 直接建产物目录本身——不取 parent（相对单级目录名时 parent 为 null 会 NPE）
            Files.createDirectories(Path.of(outputDir));
            int written = 0;
            updateProgress(taskId, 0, "读取中");
            try (OutputStream os = Files.newOutputStream(out);
                 Writer writer = CsvWriter.open(os)) {
                CsvWriter.writeHeader(writer, columns);
                int offset = 0;
                while (true) {
                    List<Map<String, Object>> batch = fetchBatch(projectId, view, batchSize, offset);
                    if (batch.isEmpty()) {
                        break;
                    }
                    for (Map<String, Object> row : batch) {
                        CsvWriter.writeMapRow(writer, row, columns);
                        written++;
                    }
                    offset += batch.size();
                    // TASK-039：进度回写（视图 F 可见进度；按已写行数估算，
                    // 无全表 COUNT——避免大项目二次全扫）
                    updateProgress(taskId, written, "写出中");
                    if (batch.size() < batchSize) {
                        break;
                    }
                }
            }
            return written;
        } catch (IOException e) {
            LOG.error("导出写出失败: taskId={} err={}", taskId, e.toString());
            throw new ExportException(ERR_STORAGE, "导出写出失败: " + e.getMessage());
        }
    }

    /** 取一批数据（分批拉取，不全量进内存）。 */
    private List<Map<String, Object>> fetchBatch(long projectId, String view, int limit, int offset) {
        return tx.inTx(session -> {
            ExportViewMapper views = session.getMapper(ExportViewMapper.class);
            List<Map<String, Object>> rows;
            switch (view) {
                case VIEW_VERSIONS -> rows = views.versionRows(projectId, limit, offset);
                case VIEW_LICENSES -> rows = views.licenseRows(projectId, limit, offset);
                default -> rows = views.assetRows(projectId, limit, offset);
            }
            return enrichRows(session, view, rows);
        });
    }

    /** 行数据补全（标签聚合、到期状态、授权状态——固定核心列语义）。 */
    private List<Map<String, Object>> enrichRows(org.apache.ibatis.session.SqlSession session,
                                                 String view, List<Map<String, Object>> rows) {
        if (rows.isEmpty()) {
            return rows;
        }
        if (VIEW_ASSETS.equals(view)) {
            var tagMapper = session.getMapper(com.hermitix.domain.mapper.AssetTagMapper.class);
            var tagLookup = session.getMapper(com.hermitix.domain.mapper.TagMapper.class);
            for (Map<String, Object> row : rows) {
                Object idObj = cell(row, "id");
                long assetId = idObj == null ? 0L : ((Number) idObj).longValue();
                List<String> names = new ArrayList<>();
                for (Long tagId : tagMapper.selectTagIdsByAsset(assetId)) {
                    var tag = tagLookup.selectById(tagId);
                    if (tag != null) {
                        names.add(tag.getName());
                    }
                }
                row.put("tags", String.join(",", names));
                row.put("license_status", licenseStatus(row));
            }
        } else if (VIEW_LICENSES.equals(view)) {
            for (Map<String, Object> row : rows) {
                row.put("expiry_status", licenseStatus(row));
            }
        }
        return rows;
    }

    /** 授权状态（到期状态口径：未登记 / 未到期 / 临期 / 已到期）。 */
    private static String licenseStatus(Map<String, Object> row) {
        Object src = cell(row, "license_source");
        Object type = cell(row, "license_type");
        Object expire = cell(row, "license_expire_at");
        if (src == null && type == null && expire == null) {
            return "UNREGISTERED";
        }
        if (expire == null) {
            return "NO_EXPIRY";
        }
        java.time.LocalDateTime exp;
        if (expire instanceof java.time.LocalDateTime dt) {
            exp = dt;
        } else if (expire instanceof java.sql.Timestamp ts) {
            // JDBC 驱动读回 TIMESTAMP 常为 java.sql.Timestamp（java.util.Date 的子类，故须先判）
            exp = ts.toLocalDateTime();
        } else if (expire instanceof java.util.Date d) {
            exp = java.time.LocalDateTime.ofInstant(d.toInstant(), java.time.ZoneOffset.UTC);
        } else {
            try {
                exp = java.time.LocalDateTime.parse(String.valueOf(expire));
            } catch (RuntimeException e) {
                return "UNKNOWN";
            }
        }
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        if (exp.isBefore(now)) {
            return "EXPIRED";
        }
        if (exp.isBefore(now.plusDays(30))) {
            return "EXPIRING";
        }
        return "VALID";
    }

    /** 产物路径（export.output-dir 下按任务 id 命名）。 */
    private Path resolveOutputPath(long taskId, String view) {
        String outputDir = config.getString("export.output-dir");
        return Path.of(outputDir, "export-" + taskId + "-" + view.toLowerCase(java.util.Locale.ROOT) + ".csv");
    }

    /**
     * 从查询结果 Map 取值（键名大小写不敏感）。
     *
     * <p>为什么需要：JDBC 驱动的 {@code Map} 结果键名沿用数据库返回的列名大小写——
     * MySQL 返回别名原样（H2 在 MODE=MySQL 下可能返回大写）。若直接
     * {@code map.get("project_id")}，同一份代码在两种数据库上行为不同（静默取到 null）。
     * 本方法统一按小写匹配，保证跨库一致。
     */
    private static Object cell(Map<String, Object> row, String key) {
        if (row == null) {
            return null;
        }
        Object direct = row.get(key);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    /** 任务视图（响应体）。 */
    private static Map<String, Object> exportTaskView(ExportTask task) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("task_id", task.getId());
        m.put("project_id", task.getProjectId());
        m.put("view_type", task.getViewType());
        m.put("status", task.getStatus());
        m.put("row_count", task.getRowCount());
        m.put("progress", task.getProgress() == null ? 0 : task.getProgress());
        m.put("progress_note", task.getProgressNote());
        m.put("file_path", task.getFilePath());
        m.put("error_msg", task.getErrorMsg());
        m.put("created_at", task.getCreatedAt());
        m.put("finished_at", task.getFinishedAt());
        return m;
    }

    /** 模板（值域由 SystemConfig 托管）。 */
    private record ExportTemplate(String view, List<String> fixedColumns, List<String> optionalColumns) {
    }
}
