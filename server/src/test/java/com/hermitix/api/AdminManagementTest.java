package com.hermitix.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hermitix.config.ConfigLoader;
import com.hermitix.export.ExportQueue;
import com.hermitix.domain.DomainDataSource;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.AssetMapper;
import com.hermitix.domain.mapper.AssetVersionMapper;
import com.hermitix.domain.mapper.CategoryMapper;
import com.hermitix.domain.mapper.FileBlobMapper;
import com.hermitix.domain.mapper.ProjectMapper;
import com.hermitix.domain.mapper.ProjectMemberMapper;
import com.hermitix.domain.mapper.SystemConfigMapper;
import com.hermitix.domain.mapper.TagMapper;
import com.hermitix.domain.mapper.UserMapper;
import com.hermitix.domain.model.Asset;
import com.hermitix.domain.model.AssetVersion;
import com.hermitix.domain.model.Category;
import com.hermitix.domain.model.FileBlob;
import com.hermitix.domain.model.Project;
import com.hermitix.domain.model.ProjectMember;
import com.hermitix.domain.model.SystemConfig;
import com.hermitix.domain.model.Tag;
import com.hermitix.domain.model.User;
import com.hermitix.net.AuthContext;
import com.hermitix.net.AuthFilter;
import com.hermitix.net.HttpRouter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M6 管理端点族测试（TASK-033 存储统计 + TASK-034 资产导出）。
 *
 * <p>覆盖设计约束逐条：
 * <ul>
 *   <li>存储统计：逻辑总量/物理占用/去重节省量=逻辑−物理、项目占用 Top、类型分布、
 *       project_id 隔离；反例：非系统管理员 1006；</li>
 *   <li>资产导出：三视图、模板缺失显式失败（2001，不兜底）、固定核心列 + 可配扩展列、
 *       CSV UTF-8 BOM + 首行字段名 + 字段转义、任务化（export_task 落终态）、
 *       每次导出写审计、授权台账限管理员（1006）、跨项目隔离；</li>
 * </ul>
 */
class AdminManagementTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TxTemplate tx;
    private HttpRouter router;
    private ConfigLoader cfg;
    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private long sysAdminId;
    private long memberId;
    private long projectId;
    private long categoryId;
    private Path outputDir;

    @BeforeEach
    void setUp() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mist-admin-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (java.sql.Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            String ddl = Files.readString(Path.of("src/test/resources/fixture-domain-schema.sql"));
            StringBuilder cleaned = new StringBuilder();
            for (String line : ddl.split("\\R")) {
                if (!line.trim().startsWith("--")) {
                    cleaned.append(line).append(System.lineSeparator());
                }
            }
            for (String stmt : cleaned.toString().split(";")) {
                if (!stmt.isBlank()) {
                    st.execute(stmt);
                }
            }
        }
        tx = new TxTemplate(DomainDataSource.build(ds));
        cfg = ConfigLoader.load(Path.of("src/test/resources/fixture-auth-config.yml"));
        outputDir = Path.of(System.getProperty("java.io.tmpdir"),
                "mist-export-test-" + UUID.randomUUID());
        Files.createDirectories(outputDir);

        sysAdminId = newUser("sys_" + tag, "SYS_ADMIN");
        memberId = newUser("mem_" + tag, "USER");
        projectId = newProject("管理-" + tag, sysAdminId);
        categoryId = newCategory(projectId, "管理目录");
        addMember(projectId, memberId, "PROJECT_MEMBER");
        seedExportTemplates();
    }

    // ---------------- 夹具造数 ----------------

    private long newUser(String username, String globalRole) {
        return tx.inTx(s -> {
            User u = new User();
            u.setUsername(username);
            u.setPasswordHash("x");
            u.setGlobalRole(globalRole);
            u.setStatus("ACTIVE");
            s.getMapper(UserMapper.class).insert(u);
            return u.getId();
        });
    }

    private long newProject(String name, long adminUserId) {
        return tx.inTx(s -> {
            Project p = new Project();
            p.setName(name);
            p.setStatus("ACTIVE");
            p.setGuestDownloadEnabled(0);
            p.setCreatedBy(adminUserId);
            s.getMapper(ProjectMapper.class).insert(p);
            return p.getId();
        });
    }

    private void addMember(long projId, long userId, String role) {
        tx.inTxVoid(s -> {
            ProjectMember m = new ProjectMember();
            m.setProjectId(projId);
            m.setUserId(userId);
            m.setProjectRole(role);
            m.setCreatedBy(sysAdminId);
            s.getMapper(ProjectMemberMapper.class).insert(m);
        });
    }

    private long newCategory(long projId, String name) {
        return tx.inTx(s -> {
            Category c = new Category();
            c.setProjectId(projId);
            c.setParentId(null);
            c.setName(name);
            c.setCreatedBy(sysAdminId);
            s.getMapper(CategoryMapper.class).insert(c);
            return c.getId();
        });
    }

    private long newTag(long projId, String name) {
        return tx.inTx(s -> {
            Tag t = new Tag();
            t.setProjectId(projId);
            t.setName(name);
            s.getMapper(TagMapper.class).insert(t);
            return t.getId();
        });
    }

    /** 造素材 + 版本 + blob（逻辑/物理口径可验证）。 */
    private long newAsset(String name, long size, String licenseSource, LocalDateTime expire) {
        return tx.inTx(s -> {
            Asset a = new Asset();
            a.setProjectId(projectId);
            a.setCategoryId(categoryId);
            a.setName(name);
            a.setType("ART2D");
            a.setSize(size);
            a.setLicenseSource(licenseSource);
            a.setLicenseType(licenseSource == null ? null : "OWN");
            a.setLicenseExpireAt(expire);
            a.setStatus("NORMAL");
            a.setCreatedBy(sysAdminId);
            s.getMapper(AssetMapper.class).insert(a);

            FileBlob b = new FileBlob();
            b.setHash(String.format("%064x", a.getId()));
            b.setObjectKey(b.getHash());
            b.setSize(size);
            b.setRefCount(1);
            s.getMapper(FileBlobMapper.class).insert(b);

            AssetVersion v = new AssetVersion();
            v.setAssetId(a.getId());
            v.setVersionNo(1);
            v.setBlobId(b.getId());
            v.setSize(size);
            v.setChangeType("UPLOAD");
            v.setStatus("NORMAL");
            v.setCreatedBy(sysAdminId);
            s.getMapper(AssetVersionMapper.class).insert(v);

            s.getMapper(AssetMapper.class).updateCurrentVersion(a.getId(), size, v.getId());
            return a.getId();
        });
    }

    /** 导出模板种子（SystemConfig 托管——模板缺失即显式失败，故此处提供基线）。 */
    private void seedExportTemplates() {
        tx.inTxVoid(s -> {
            putConfig(s, "export.template.assets",
                    "{\"view\":\"ASSETS\",\"fixed_columns\":[\"id\",\"name\",\"type\",\"category\",\"tags\",\"license_status\",\"current_version_no\",\"size\"],"
                            + "\"optional_columns\":[\"description\"]}");
            putConfig(s, "export.template.versions",
                    "{\"view\":\"VERSIONS\",\"fixed_columns\":[\"asset_id\",\"asset_name\",\"version_no\",\"change_type\",\"created_by\",\"created_at\",\"size\",\"hash_prefix\"],"
                            + "\"optional_columns\":[\"comment\"]}");
            putConfig(s, "export.template.licenses",
                    "{\"view\":\"LICENSES\",\"fixed_columns\":[\"asset_id\",\"asset_name\",\"license_source\",\"license_type\",\"license_expire_at\",\"expiry_status\"],"
                            + "\"optional_columns\":[]}");
        });
    }

    private void putConfig(org.apache.ibatis.session.SqlSession s, String key, String value) {
        SystemConfig c = new SystemConfig();
        c.setKey(key);
        c.setValue(value);
        c.setDescription("测试模板");
        c.setUpdatedBy(sysAdminId);
        s.getMapper(SystemConfigMapper.class).insert(c);
    }

    // ---------------- HTTP 调用 ----------------

    private JsonNode call(String token, String method, String path, String reqBody) {
        AuthContext.SessionUserResolver resolver = tk -> {
            if (tk.equals("sys")) {
                return new AuthContext.SessionIdentity(sysAdminId, "u", "U", "SYS_ADMIN");
            }
            if (tk.equals("mem")) {
                return new AuthContext.SessionIdentity(memberId, "m", "M", "USER");
            }
            return null;
        };
        EmbeddedChannel ch = new EmbeddedChannel(new AuthFilter(router, resolver),
                new com.hermitix.net.NettyBootstrap.DispatcherHandler(router));
        FullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1,
                HttpMethod.valueOf(method), path);
        req.headers().set(HttpHeaderNames.AUTHORIZATION, "Bearer " + token);
        req.headers().set(AuthFilter.PROJECT_HEADER, String.valueOf(projectId));
        if (reqBody != null) {
            req.content().writeBytes(reqBody.getBytes(CharsetUtil.UTF_8));
        }
        ch.writeInbound(req);
        FullHttpResponse resp = ch.readOutbound();
        ch.close();
        assertNotNull(resp, "响应消失（handler 异常逃逸）");
        String text = resp.content().toString(CharsetUtil.UTF_8);
        try {
            return JSON.readTree(text);
        } catch (Exception e) {
            fail("非信封响应: " + text);
            return null;
        }
    }

    /**
     * 二进制响应调用（导出产物下载端点返回 CSV 字节流，非 JSON 信封）。
     */
    private FullHttpResponse callBinary(String token, String method, String path) {
        AuthContext.SessionUserResolver resolver = tk -> {
            if (tk.equals("sys")) {
                return new AuthContext.SessionIdentity(sysAdminId, "u", "U", "SYS_ADMIN");
            }
            if (tk.equals("mem")) {
                return new AuthContext.SessionIdentity(memberId, "m", "M", "USER");
            }
            return null;
        };
        EmbeddedChannel ch = new EmbeddedChannel(new AuthFilter(router, resolver),
                new com.hermitix.net.NettyBootstrap.DispatcherHandler(router));
        FullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1,
                HttpMethod.valueOf(method), path);
        req.headers().set(HttpHeaderNames.AUTHORIZATION, "Bearer " + token);
        req.headers().set(AuthFilter.PROJECT_HEADER, String.valueOf(projectId));
        ch.writeInbound(req);
        FullHttpResponse resp = ch.readOutbound();
        ch.close();
        assertNotNull(resp, "响应消失（handler 异常逃逸）");
        return resp;
    }

    /**
     * TASK-039：等待导出任务落终态（异步化后创建不再同步完成）。
     *
     * <p>返回任务 data；超时或 FAILED 时断言失败（不静默等）。
     */
    private JsonNode awaitExportDone(long taskId) throws Exception {
        for (int i = 0; i < 200; i++) {
            JsonNode resp = call("sys", "GET", "/api/v1/admin/exports/" + taskId, null);
            assertEquals("0", resp.get("code").asText(), resp.toString());
            JsonNode data = resp.get("data");
            String status = data.get("status").asText();
            if ("DONE".equals(status)) {
                return data;
            }
            if ("FAILED".equals(status)) {
                fail("导出任务失败：" + data.get("error_msg").asText());
            }
            Thread.sleep(25);
        }
        fail("导出任务未在 5 秒内落终态（taskId=" + taskId + "）");
        return null;
    }

    private void registerRoutes() {
        AuthService.AuditRecorder audit = new AuditTrailWriter();
        AssetService assetService = new AssetService(tx, new ProjectAuthz(tx), () -> audit);
        AdminService adminService = new AdminService(tx, new ProjectAuthz(tx), null, () -> audit);
        ExportQueue exportQueue = new ExportQueue();
        exportQueue.start();
        AssetExportService exportService = new AssetExportService(tx, new ProjectAuthz(tx), cfg,
                exportQueue, () -> audit);
        router = new HttpRouter();
        AssetHandler.register(router, assetService);
        com.hermitix.export.ExportCleanupTask exportCleanup =
                new com.hermitix.export.ExportCleanupTask(tx, cfg);
        AdminHandler.register(router, adminService, exportService, exportCleanup);
    }

    // ---------------- 存储统计 ----------------

    @Test
    @DisplayName("正例：存储统计口径——去重节省量=逻辑总量−物理占用 + 项目 Top + 类型分布")
    void storageStatsTotals() {
        registerRoutes();
        // 两个素材各 100 字节，逻辑总量 200；物理占用亦为 200（同 hash 不去重则逻辑=物理）
        newAsset("统计甲", 100L, null, null);
        newAsset("统计乙", 200L, null, null);

        JsonNode resp = call("sys", "GET", "/api/v1/admin/stats", null);
        assertEquals("0", resp.get("code").asText());
        JsonNode cap = resp.get("data").get("capacity");
        assertEquals(300L, cap.get("logical_total_bytes").asLong(), "逻辑总量=版本字节累计");
        assertEquals(300L, cap.get("physical_bytes").asLong(), "物理占用=file_blob 字节和");
        assertEquals(0L, cap.get("dedup_saved_bytes").asLong(), "无去重时节省量为 0");
        assertEquals(2, cap.get("asset_count").asInt());

        assertTrue(resp.get("data").get("top_projects").size() >= 1, "项目占用 Top 非空");
        assertEquals(projectId, resp.get("data").get("top_projects").get(0).get("project_id").asLong());
        assertTrue(resp.get("data").get("type_distribution").size() >= 1, "类型分布非空");
    }

    @Test
    @DisplayName("正例：去重场景——同内容两版本，物理占用小于逻辑总量，节省量=差值")
    void storageStatsDedupSaving() {
        registerRoutes();
        // 同 hash 的两个版本 → file_blob 一条 → 物理 100，逻辑 200
        long aid = tx.inTx(s -> {
            Asset a = new Asset();
            a.setProjectId(projectId);
            a.setCategoryId(categoryId);
            a.setName("去重甲");
            a.setType("ART2D");
            a.setSize(100L);
            a.setStatus("NORMAL");
            a.setCreatedBy(sysAdminId);
            s.getMapper(AssetMapper.class).insert(a);
            FileBlob b = new FileBlob();
            b.setHash(String.format("%064x", 999999L));
            b.setObjectKey(b.getHash());
            b.setSize(100L);
            b.setRefCount(2);
            s.getMapper(FileBlobMapper.class).insert(b);
            for (int vn = 1; vn <= 2; vn++) {
                AssetVersion v = new AssetVersion();
                v.setAssetId(a.getId());
                v.setVersionNo(vn);
                v.setBlobId(b.getId());
                v.setSize(100L);
                v.setChangeType("UPLOAD");
                v.setStatus("NORMAL");
                v.setCreatedBy(sysAdminId);
                s.getMapper(AssetVersionMapper.class).insert(v);
            }
            return a.getId();
        });

        JsonNode resp = call("sys", "GET", "/api/v1/admin/stats", null);
        JsonNode cap = resp.get("data").get("capacity");
        assertEquals(200L, cap.get("logical_total_bytes").asLong(), "逻辑总量按版本累计=200");
        assertEquals(100L, cap.get("physical_bytes").asLong(), "物理占用按去重对象=100");
        assertEquals(100L, cap.get("dedup_saved_bytes").asLong(), "去重节省量=逻辑−物理=100");
        assertTrue(aid > 0);
    }

    @Test
    @DisplayName("反例：非系统管理员查存储统计被拒（1006）")
    void nonSysAdminCannotReadStats() {
        registerRoutes();
        JsonNode resp = call("mem", "GET", "/api/v1/admin/stats", null);
        assertEquals("1006", resp.get("code").asText(), "普通用户无存储统计权");
    }

    // ---------------- 资产导出 ----------------

    @Test
    @DisplayName("正例：资产清单导出——CSV 落盘、UTF-8 BOM、首行字段名、固定核心列齐全")
    void assetExportProducesCsv() throws Exception {
        registerRoutes();
        long tagId = newTag(projectId, "导出标签");
        tx.inTxVoid(s -> s.getMapper(com.hermitix.domain.mapper.AssetTagMapper.class)
                .insert(assetIdOf(newAsset("导出甲", 10L, null, null)), tagId));
        newAsset("导出乙", 20L, null, null);

        JsonNode resp = call("sys", "POST", "/api/v1/admin/exports",
                "{\"view\":\"ASSETS\",\"template_key\":\"export.template.assets\"}");
        assertEquals("0", resp.get("code").asText(), resp.toString());
        long taskId = resp.get("data").get("task_id").asLong();
        JsonNode done = awaitExportDone(taskId);
        assertEquals("DONE", done.get("status").asText(), "任务化落终态");
        assertEquals(2, done.get("row_count").asInt(), "导出行数");

        String path = done.get("file_path").asText();
        byte[] raw = Files.readAllBytes(Path.of(path));
        assertEquals((byte) 0xEF, raw[0], "UTF-8 BOM 首字节");
        assertEquals((byte) 0xBB, raw[1]);
        assertEquals((byte) 0xBF, raw[2]);
        String text = new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
        String[] lines = text.split("\r\n");
        assertTrue(lines[0].startsWith("id,name,type,category,tags"), "首行为字段名: " + lines[0]);
        assertTrue(lines[0].contains("license_status"), "固定核心列含授权状态");
        assertTrue(lines[0].contains("current_version_no"), "固定核心列含当前版本号");
        assertEquals(3, lines.length, "表头 + 2 行数据");
        assertTrue(text.contains("导出标签"), "标签聚合入列");
    }

    @Test
    @DisplayName("正例：导出产物可下载——HTTP 取回的字节与落盘文件一致（含 UTF-8 BOM）")
    void exportArtifactDownloadable() throws Exception {
        registerRoutes();
        newAsset("下载甲", 10L, null, null);

        JsonNode created = call("sys", "POST", "/api/v1/admin/exports",
                "{\"view\":\"ASSETS\",\"template_key\":\"export.template.assets\"}");
        assertEquals("0", created.get("code").asText(), created.toString());
        long taskId = created.get("data").get("task_id").asLong();
        JsonNode done = awaitExportDone(taskId);
        String diskPath = done.get("file_path").asText();
        FullHttpResponse resp = callBinary("sys", "GET",
                "/api/v1/admin/exports/" + taskId + "/file");
        assertEquals(200, resp.status().code(), "下载应 200");
        assertEquals("text/csv; charset=UTF-8",
                resp.headers().get(HttpHeaderNames.CONTENT_TYPE));
        assertTrue(resp.headers().get(HttpHeaderNames.CONTENT_DISPOSITION).toString()
                .contains("attachment"), "带 Content-Disposition attachment");

        byte[] body = new byte[resp.content().readableBytes()];
        resp.content().getBytes(resp.content().readerIndex(), body);
        byte[] disk = Files.readAllBytes(Path.of(diskPath));
        assertArrayEquals(disk, body, "HTTP 取回字节与落盘文件一致");
        assertEquals((byte) 0xEF, body[0], "UTF-8 BOM 首字节");
    }

    @Test
    @DisplayName("反例：普通成员下载导出产物被拒（1006，产物含盘点数据）")
    void exportDownloadForbiddenForMember() throws Exception {
        registerRoutes();
        newAsset("越权甲", 10L, null, null);
        JsonNode created = call("sys", "POST", "/api/v1/admin/exports",
                "{\"view\":\"ASSETS\",\"template_key\":\"export.template.assets\"}");
        long taskId = created.get("data").get("task_id").asLong();

        FullHttpResponse resp = callBinary("mem", "GET",
                "/api/v1/admin/exports/" + taskId + "/file");
        assertEquals(403, resp.status().code(), "普通成员应 403");
        JsonNode body = JSON.readTree(resp.content().toString(CharsetUtil.UTF_8));
        assertEquals("1006", body.get("code").asText(), body.toString());
    }

    @Test
    @DisplayName("反例：下载不存在的导出任务显式失败（4008，非空响应）")
    void exportDownloadUnknownTask() throws Exception {
        registerRoutes();
        FullHttpResponse resp = callBinary("sys", "GET", "/api/v1/admin/exports/999999/file");
        assertEquals(404, resp.status().code(), "不存在任务应 404");
        JsonNode body = JSON.readTree(resp.content().toString(CharsetUtil.UTF_8));
        assertEquals("4008", body.get("code").asText(), body.toString());
    }

    @Test
    @DisplayName("正例：可配扩展列按请求勾选，未勾选则不出现")
    void optionalColumnsAreConfigurable() throws Exception {
        registerRoutes();
        newAsset("扩展甲", 10L, null, null);

        JsonNode withDesc = call("sys", "POST", "/api/v1/admin/exports",
                "{\"view\":\"ASSETS\",\"template_key\":\"export.template.assets\","
                        + "\"optional_columns\":[\"description\"]}");
        assertEquals("0", withDesc.get("code").asText());
        long taskId1 = withDesc.get("data").get("task_id").asLong();
        JsonNode done1 = awaitExportDone(taskId1);
        String text1 = readCsv(done1.get("file_path").asText());
        assertTrue(text1.lines().findFirst().orElse("").contains("description"), "勾选后扩展列出现");

        JsonNode withoutDesc = call("sys", "POST", "/api/v1/admin/exports",
                "{\"view\":\"ASSETS\",\"template_key\":\"export.template.assets\"}");
        long taskId2 = withoutDesc.get("data").get("task_id").asLong();
        JsonNode done2 = awaitExportDone(taskId2);
        String text2 = readCsv(done2.get("file_path").asText());
        assertFalse(text2.lines().findFirst().orElse("").contains("description"), "未勾选则扩展列缺省");
    }

    @Test
    @DisplayName("正例：版本历史与授权台账两视图可导出；授权台账含到期状态")
    void otherTwoViewsWork() throws Exception {
        registerRoutes();
        newAsset("授权甲", 30L, "THIRD_PARTY", LocalDateTime.now().plusDays(5));

        JsonNode versions = call("sys", "POST", "/api/v1/admin/exports",
                "{\"view\":\"VERSIONS\",\"template_key\":\"export.template.versions\"}");
        assertEquals("0", versions.get("code").asText());
        long taskIdV = versions.get("data").get("task_id").asLong();
        JsonNode doneV = awaitExportDone(taskIdV);
        String vText = readCsv(doneV.get("file_path").asText());
        assertTrue(vText.lines().findFirst().orElse("").contains("hash_prefix"), "版本视图含哈希前 8 位列");

        JsonNode licenses = call("sys", "POST", "/api/v1/admin/exports",
                "{\"view\":\"LICENSES\",\"template_key\":\"export.template.licenses\"}");
        assertEquals("0", licenses.get("code").asText());
        long taskIdL = licenses.get("data").get("task_id").asLong();
        JsonNode doneL = awaitExportDone(taskIdL);
        assertEquals(1, doneL.get("row_count").asInt(), "仅已登记授权的素材入账");
        String lText = readCsv(doneL.get("file_path").asText());
        assertTrue(lText.contains("EXPIRING"), "到期状态列（5 天内=临期）");
    }

    @Test
    @DisplayName("正例：异步化——创建立即返回任务句柄（不阻塞请求线程），状态为 RUNNING/DONE")
    void exportCreateReturnsImmediately() throws Exception {
        registerRoutes();
        for (int i = 0; i < 20; i++) {
            newAsset("异步甲" + i, 10L, null, null);
        }
        long begin = System.nanoTime();
        JsonNode created = call("sys", "POST", "/api/v1/admin/exports",
                "{\"view\":\"ASSETS\",\"template_key\":\"export.template.assets\"}");
        long elapsedMs = (System.nanoTime() - begin) / 1_000_000L;
        assertEquals("0", created.get("code").asText(), created.toString());
        long taskId = created.get("data").get("task_id").asLong();
        assertTrue(taskId > 0, "返回任务句柄（客户端据此轮询进度）");
        // 异步语义：创建调用不等待 CSV 写出（耗时远小于同步写盘）
        assertTrue(elapsedMs < 3000, "创建应快速返回（实测 " + elapsedMs + "ms）");
        // 状态可查：RUNNING（进行中）或 DONE（已完成）
        JsonNode st = call("sys", "GET", "/api/v1/admin/exports/" + taskId, null);
        String status = st.get("data").get("status").asText();
        assertTrue("RUNNING".equals(status) || "DONE".equals(status),
                "状态为 RUNNING/DONE: " + status);
        // 进度字段存在且完成态为 100
        assertTrue(st.get("data").has("progress"), "进度字段存在（视图 F 可见进度）");
        JsonNode done = awaitExportDone(taskId);
        assertEquals(100, done.get("progress").asInt(), "完成态进度为 100");
    }

    @Test
    @DisplayName("正例：导出任务列表可查（队列视图数据源——P6 视图 F）")
    void exportTaskListQueryable() throws Exception {
        registerRoutes();
        newAsset("列表甲", 10L, null, null);
        JsonNode created = call("sys", "POST", "/api/v1/admin/exports",
                "{\"view\":\"ASSETS\",\"template_key\":\"export.template.assets\"}");
        long taskId = created.get("data").get("task_id").asLong();
        awaitExportDone(taskId);

        JsonNode list = call("sys", "GET", "/api/v1/admin/exports?page=1&size=20", null);
        assertEquals("0", list.get("code").asText(), list.toString());
        assertTrue(list.get("data").get("total").asInt() >= 1, "列表含已建任务");
        boolean found = false;
        for (JsonNode row : list.get("data").get("list")) {
            if (row.get("task_id").asLong() == taskId) {
                found = true;
                // 队列项需要的字段齐备（方向/进度/状态）
                assertEquals("DONE", row.get("status").asText());
                assertEquals(100, row.get("progress").asInt(), "完成态进度 100");
                assertTrue(row.has("progress_note"), "阶段说明字段存在");
            }
        }
        assertTrue(found, "列表含本次任务 #" + taskId);
    }

    @Test
    @DisplayName("反例：普通成员查导出任务列表被拒（1006，产物含盘点数据）")
    void exportTaskListForbiddenForMember() {
        registerRoutes();
        JsonNode resp = call("mem", "GET", "/api/v1/admin/exports?page=1&size=20", null);
        assertEquals("1006", resp.get("code").asText(), resp.toString());
    }

    @Test
    @DisplayName("反例：模板缺失显式失败（2001，不内置兜底）")
    void missingTemplateFailsExplicitly() {
        registerRoutes();
        JsonNode resp = call("sys", "POST", "/api/v1/admin/exports",
                "{\"view\":\"ASSETS\",\"template_key\":\"export.template.not-exist\"}");
        assertEquals("2001", resp.get("code").asText(), "模板缺失显式失败");
        assertTrue(resp.get("message").asText().contains("模板缺失"), "错误信息指出缺失原因");
    }

    @Test
    @DisplayName("反例：未知视图被拒（2001，不静默兜底到默认视图）")
    void unknownViewRejected() {
        registerRoutes();
        JsonNode resp = call("sys", "POST", "/api/v1/admin/exports",
                "{\"view\":\"WHATEVER\"}");
        assertEquals("2001", resp.get("code").asText(), "未知视图显式失败");
    }

    @Test
    @DisplayName("反例：普通成员不可导出授权台账（1006，敏感授权信息）")
    void memberCannotExportLicenses() {
        registerRoutes();
        JsonNode resp = call("mem", "POST", "/api/v1/admin/exports",
                "{\"view\":\"LICENSES\",\"template_key\":\"export.template.licenses\"}");
        assertEquals("1006", resp.get("code").asText(), "授权台账限管理员");
    }

    @Test
    @DisplayName("反例：普通成员不可导出（项目成员以上才可；跨项目成员被拒）")
    void outsiderCannotExport() {
        registerRoutes();
        // mem 是本项目成员（可导 ASSETS）；建另一个项目，其成员不可导本项目
        long otherProject = newProject("他人-" + tag, sysAdminId);
        long outsider = newUser("out_" + tag, "USER");
        addMember(otherProject, outsider, "PROJECT_MEMBER");
        // 让 outsider 走本项目请求——AuthFilter 取 projectId 头但非成员 → 4001
        JsonNode resp = callAs(outsider, "USER", "POST", "/api/v1/admin/exports",
                "{\"view\":\"ASSETS\",\"template_key\":\"export.template.assets\"}");
        assertEquals("4001", resp.get("code").asText(), "非本项目成员被拒");
    }

    @Test
    @DisplayName("正例：每次导出记审计（操作人/项目/视图/行数）")
    void exportWritesAudit() throws Exception {
        registerRoutes();
        newAsset("审计导出甲", 10L, null, null);
        JsonNode created = call("sys", "POST", "/api/v1/admin/exports",
                "{\"view\":\"ASSETS\",\"template_key\":\"export.template.assets\"}");
        long taskId = created.get("data").get("task_id").asLong();
        // 异步化：审计由后台线程在任务完成后写入——须等任务落终态再查
        awaitExportDone(taskId);

        var rows = tx.inTx(s -> s.getMapper(com.hermitix.domain.mapper.AuditLogMapper.class)
                .selectPage(null, null, "ASSET_EXPORT", null, null, 10, 0));
        assertEquals(1, rows.size(), "导出写审计行");
        assertEquals(sysAdminId, rows.get(0).getUserId().longValue(), "审计记操作人");
        assertEquals(projectId, rows.get(0).getProjectId().longValue(), "审计记项目");
        assertTrue(rows.get(0).getDetailJson().contains("rows=1"), "审计记行数");
    }

    @Test
    @DisplayName("正例：导出任务状态可查（任务化——客户端队列可见进度）")
    void exportTaskStatusQueryable() throws Exception {
        registerRoutes();
        newAsset("任务甲", 10L, null, null);
        JsonNode created = call("sys", "POST", "/api/v1/admin/exports",
                "{\"view\":\"ASSETS\",\"template_key\":\"export.template.assets\"}");
        long taskId = created.get("data").get("task_id").asLong();

        JsonNode status = call("sys", "GET", "/api/v1/admin/exports/" + taskId, null);
        assertEquals("0", status.get("code").asText());
        // 异步化：创建即返回，状态可能是 RUNNING（进行中）或 DONE（已完成）
        String st = status.get("data").get("status").asText();
        assertTrue("RUNNING".equals(st) || "DONE".equals(st), "状态为 RUNNING/DONE: " + st);
        assertEquals(taskId, status.get("data").get("task_id").asLong());
        // 进度字段存在（视图 F 可见进度）
        assertTrue(status.get("data").has("progress"), "进度字段存在");
        // 落终态后进度为 100
        JsonNode done = awaitExportDone(taskId);
        assertEquals(100, done.get("progress").asInt(), "完成后进度 100");
    }

    @Test
    @DisplayName("正例：CSV 字段转义——含逗号/引号的字段整体加引号且内部引号翻倍")
    void csvEscapesFields() {
        assertEquals("\"a,b\"", CsvWriter.escape("a,b"));
        assertEquals("\"say \"\"hi\"\"\"", CsvWriter.escape("say \"hi\""));
        assertEquals("plain", CsvWriter.escape("plain"));
        assertEquals("", CsvWriter.escape(null));
    }

    // ---------------- 辅助 ----------------

    private long assetIdOf(long assetId) {
        return assetId;
    }

    private String readCsv(String path) throws Exception {
        byte[] raw = Files.readAllBytes(Path.of(path));
        assertEquals((byte) 0xEF, raw[0], "BOM");
        return new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
    }

    private JsonNode callAs(long userId, String role, String method, String path, String reqBody) {
        AuthContext.SessionUserResolver resolver = tk ->
                tk.equals("x") ? new AuthContext.SessionIdentity(userId, "o", "O", role) : null;
        EmbeddedChannel ch = new EmbeddedChannel(new AuthFilter(router, resolver),
                new com.hermitix.net.NettyBootstrap.DispatcherHandler(router));
        FullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1,
                HttpMethod.valueOf(method), path);
        req.headers().set(HttpHeaderNames.AUTHORIZATION, "Bearer x");
        req.headers().set(AuthFilter.PROJECT_HEADER, String.valueOf(projectId));
        if (reqBody != null) {
            req.content().writeBytes(reqBody.getBytes(CharsetUtil.UTF_8));
        }
        ch.writeInbound(req);
        FullHttpResponse resp = ch.readOutbound();
        ch.close();
        assertNotNull(resp);
        try {
            return JSON.readTree(resp.content().toString(CharsetUtil.UTF_8));
        } catch (Exception e) {
            fail("非信封响应");
            return null;
        }
    }
}
