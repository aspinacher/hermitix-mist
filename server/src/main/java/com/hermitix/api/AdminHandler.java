package com.hermitix.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hermitix.net.AuthContext;
import com.hermitix.net.HttpRouter;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 管理端点 HTTP handler（TASK-023，M6 F6.1/F6.2/F6.4；20 §5.1 管理端点族）。
 *
 * <p>DELETE /api/v1/admin/recycle/{assetId}（彻底删除；?projectId=&confirm=true） /
 * POST/GET /api/v1/admin/users、PUT /api/v1/admin/users/{userId} /
 * GET /api/v1/admin/configs、PUT /api/v1/admin/configs/{key} /
 * GET /api/v1/admin/audit-logs（TASK-032，M6 F6.2 审计检索）/
 * GET /api/v1/admin/stats（TASK-033，M6 F6.3 存储统计）。
 * 全族 authRequired=true；recycle requiresProject；users/configs 系统管理员专用。
 */
public final class AdminHandler {

    private static final Logger LOG = LoggerFactory.getLogger(AdminHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final AdminService service;
    private final AssetExportService exportService;

    /** TASK-043：导出任务超期清理（手工触发通道；调度由该任务自身承担）。 */
    private final com.hermitix.export.ExportCleanupTask exportCleanup;

    public AdminHandler(AdminService service, AssetExportService exportService,
                            com.hermitix.export.ExportCleanupTask exportCleanup) {
        this.service = service;
        this.exportService = exportService;
        this.exportCleanup = exportCleanup;
    }

    public static void register(HttpRouter router, AdminService service, AssetExportService exportService,
                                com.hermitix.export.ExportCleanupTask exportCleanup) {
        AdminHandler h = new AdminHandler(service, exportService, exportCleanup);
        router.register(new HttpRouter.RouteMeta("/api/v1/admin/recycle/{assetId}", "DELETE", true, false, true),
                (req, ctx) -> h.purge(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/admin/users", "POST", true, false, false),
                (req, ctx) -> h.createUser(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/admin/users", "GET", true, false, false),
                (req, ctx) -> h.listUsers(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/admin/users/{userId}", "PUT", true, false, false),
                (req, ctx) -> h.updateUser(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/admin/configs", "GET", true, false, false),
                (req, ctx) -> h.listConfigs(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/admin/configs/{key:text}", "PUT", true, false, false),
                (req, ctx) -> h.updateConfig(req, ctx));
        // TASK-032：M6 F6.2 审计检索（20 §5.1 契约标 M1 批次，此前未实现）
        router.register(new HttpRouter.RouteMeta("/api/v1/admin/audit-logs", "GET", true, false, false),
                (req, ctx) -> h.listAuditLogs(req, ctx));
        // TASK-033：M6 F6.3 存储统计（20 §5.1 契约标 M1 批次，此前未实现）
        router.register(new HttpRouter.RouteMeta("/api/v1/admin/stats", "GET", true, false, false),
                (req, ctx) -> h.storageStats(req, ctx));
        // TASK-037：M6 F6.1 回收站列表（全局视图 system admin / 项目级视图 project admin）
        router.register(new HttpRouter.RouteMeta("/api/v1/admin/recycle", "GET", true, false, false),
                (req, ctx) -> h.listRecycle(req, ctx));
        // TASK-034：M6 F6.3 资产导出（任务化：创建 + 状态查询）
        // requiresProject=true——导出严格按项目过滤，项目头是必填隔离参数（01 §5.4）
        router.register(new HttpRouter.RouteMeta("/api/v1/admin/exports", "POST", true, false, true),
                (req, ctx) -> h.createExport(req, ctx));
        // TASK-040：导出任务列表（队列视图数据源——P6 视图 F 需要列表而非单查）
        router.register(new HttpRouter.RouteMeta("/api/v1/admin/exports", "GET", true, false, true),
                (req, ctx) -> h.listExports(req, ctx));
        // TASK-043：导出任务超期清理手工触发（运维通道；调度间隔外置，默认一日一次）
        router.register(new HttpRouter.RouteMeta("/api/v1/admin/exports/cleanup", "POST", true, false, false),
                (req, ctx) -> h.cleanupExports(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/admin/exports/{taskId}", "GET", true, false, false),
                (req, ctx) -> h.exportStatus(req, ctx));
        // TASK-038：导出产物下载（补齐「任务化入下载队列」的取回一环——此前只查状态取不到文件）
        router.register(new HttpRouter.RouteMeta("/api/v1/admin/exports/{taskId}/file", "GET", true, false, false),
                (req, ctx) -> h.downloadExport(req, ctx));
    }

    private long requireProjectId(ChannelHandlerContext ctx) {
        AuthContext auth = AuthContext.current(ctx);
        if (auth == null || auth.projectId() == null) {
            throw new AdminService.AdminException(
                    AdminService.ERR_BAD_REQUEST, "缺少 X-Project-Id（project_id 隔离强制）");
        }
        return auth.projectId();
    }

    public void purge(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            Matcher m = Pattern.compile("^/api/v1/admin/recycle/(\\d+)$")
                    .matcher(path(req.uri()));
            if (!m.matches()) {
                throw new AdminService.AdminException(
                        AdminService.ERR_ASSET_NOT_FOUND, "路径不匹配");
            }
            long assetId = Long.parseLong(m.group(1));
            Map<String, String> q = query(req.uri());
            boolean confirm = "true".equalsIgnoreCase(q.getOrDefault("confirm", "false"));
            Map<String, Object> data = service.purge(AuthContext.current(ctx), projectId,
                    assetId, confirm);
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AdminService.AdminException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("彻底删除未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    public void createUser(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            JsonNode body = JSON.readTree(req.content().toString(CharsetUtil.UTF_8));
            Map<String, Object> data = service.createUser(AuthContext.current(ctx),
                    body.path("username").asText(null), body.path("password").asText(null),
                    body.path("display_name").asText(null), body.path("global_role").asText(null));
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AdminService.AdminException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("创建账户未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    public void listUsers(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            Map<String, String> q = query(req.uri());
            Map<String, Object> data = service.listUsers(AuthContext.current(ctx),
                    q.get("status"), parseInt(q.get("page")), parseInt(q.get("size")));
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AdminService.AdminException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("账户列表未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    public void updateUser(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            Matcher m = Pattern.compile("^/api/v1/admin/users/(\\d+)$")
                    .matcher(path(req.uri()));
            if (!m.matches()) {
                throw new AdminService.AdminException(
                        AdminService.ERR_USER_NOT_FOUND, "路径不匹配");
            }
            long userId = Long.parseLong(m.group(1));
            JsonNode body = JSON.readTree(req.content().toString(CharsetUtil.UTF_8));
            Map<String, Object> data = service.updateUser(AuthContext.current(ctx), userId,
                    body.path("display_name").asText(null), body.path("status").asText(null),
                    body.path("new_password").asText(null));
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AdminService.AdminException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("账户编辑未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    /** 发起资产导出（三视图；模板存 SystemConfig，缺失显式失败）。 */
    public void createExport(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            long projectId = requireProjectId(ctx);
            Map<String, Object> body = readJsonObject(req);
            List<String> optional = new ArrayList<>();
            Object cols = body.get("optional_columns");
            if (cols instanceof List<?> list) {
                for (Object o : list) {
                    optional.add(String.valueOf(o));
                }
            }
            Map<String, Object> data = exportService.createExport(AuthContext.current(ctx), projectId,
                    str(body.get("view")),
                    str(body.get("template_key")),
                    optional);
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AssetExportService.ExportException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (AdminService.AdminException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("资产导出未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    /** 导出任务状态查询（任务化——客户端任务队列可见进度）。 */
    public void exportStatus(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            Matcher m = Pattern.compile("^/api/v1/admin/exports/(\\d+)$")
                    .matcher(path(req.uri()));
            if (!m.matches()) {
                throw new AssetExportService.ExportException(
                        AssetExportService.ERR_BAD_REQUEST, "路径不匹配");
            }
            long taskId = Long.parseLong(m.group(1));
            Map<String, Object> data = exportService.exportStatus(AuthContext.current(ctx), taskId);
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AssetExportService.ExportException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("导出任务查询未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    /**
     * 回收站列表（M6 F6.1；20 §5.1 GET /api/v1/admin/recycle）。
     *
     * <p>视图口径：系统管理员全局（不带 projectId）/ 项目管理员项目级（带 projectId）。
     */
    public void listRecycle(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            Map<String, String> q = query(req.uri());
            Map<String, Object> data = service.listRecycle(AuthContext.current(ctx),
                    parseLongOrNull(q.get("projectId")),
                    q.get("sort"),
                    parseInt(q.get("page")),
                    parseInt(q.get("size")));
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AdminService.AdminException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("回收站列表未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    /**
     * 导出任务列表（TASK-040；20 §5.1 GET /api/v1/admin/exports）。
     *
     * <p>队列视图数据源（P6 视图 F）——项目内任务按创建时间倒序，含进行中项与进度。
     */
    /**
     * 导出任务超期清理手工触发（TASK-043；20 §5.1 POST /api/v1/admin/exports/cleanup）。
     *
     * <p>仅系统管理员；返回本次回收的任务数。调度侧另有外置间隔的自动清理。
     */
    public void cleanupExports(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            AuthContext auth = AuthContext.current(ctx);
            if (auth == null || !"SYS_ADMIN".equals(auth.identity().globalRole())) {
                writeJson(ctx, HttpResponseStatus.FORBIDDEN, envelope("1006", "仅系统管理员可触发清理", null));
                return;
            }
            int removed = exportCleanup.cleanupOnce();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("removed", removed);
            data.put("retention_days", exportCleanup.retentionDays());
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (Exception ex) {
            LOG.error("导出清理未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR,
                    envelope("500", "服务内部错误", null));
        }
    }


    public void listExports(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            long projectId = requireProjectId(ctx);
            Map<String, String> q = query(req.uri());
            Map<String, Object> data = exportService.listExports(AuthContext.current(ctx), projectId,
                    parseInt(q.get("page")), parseInt(q.get("size")));
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AssetExportService.ExportException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (AdminService.AdminException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("导出任务列表未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR,
                    envelope("500", "服务内部错误", null));
        }
    }


    /**
     * 导出产物下载（M6 F6.3；20 §5.1 GET /api/v1/admin/exports/{taskId}/file）。
     *
     * <p>返回 CSV 字节流（非 JSON 信封）——Content-Disposition 带文件名，
     * 便于客户端直接落盘。
     */
    public void downloadExport(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            Matcher m = Pattern.compile("^/api/v1/admin/exports/(\\d+)/file$")
                    .matcher(path(req.uri()));
            if (!m.matches()) {
                throw new AssetExportService.ExportException(
                        AssetExportService.ERR_BAD_REQUEST, "路径不匹配");
            }
            long taskId = Long.parseLong(m.group(1));
            byte[] bytes = exportService.downloadExport(AuthContext.current(ctx), taskId);
            FullHttpResponse resp = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                    io.netty.buffer.Unpooled.copiedBuffer(bytes));
            resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/csv; charset=UTF-8");
            resp.headers().set(HttpHeaderNames.CONTENT_DISPOSITION,
                    "attachment; filename=\"export-" + taskId + ".csv\"");
            resp.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, resp.content().readableBytes());
            ctx.writeAndFlush(resp);
        } catch (AssetExportService.ExportException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            // 权限异常（1006 普通成员/非项目管理员）——不可落入通用异常分支（否则 500 掩盖 403）
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (NumberFormatException ex) {
            writeJson(ctx, HttpResponseStatus.BAD_REQUEST,
                    envelope("2001", "taskId 非法", null));
        } catch (Exception ex) {
            LOG.error("导出产物下载未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR,
                    envelope("500", "服务内部错误", null));
        }
    }

    /** 存储统计（系统管理员；容量总览 + 项目占用 Top + 类型分布）。 */
    public void storageStats(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            Map<String, String> q = query(req.uri());
            Map<String, Object> data = service.storageStats(AuthContext.current(ctx),
                    parseLongOrNull(q.get("projectId")),
                    parseInt(q.get("top")));
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AdminService.AdminException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("存储统计未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    /** 审计检索（系统管理员；按项目/用户/动作/时间窗筛选 + 分页）。 */
    public void listAuditLogs(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            Map<String, String> q = query(req.uri());
            Map<String, Object> data = service.listAuditLogs(AuthContext.current(ctx),
                    parseLongOrNull(q.get("projectId")),
                    parseLongOrNull(q.get("userId")),
                    q.get("action"),
                    parseTimeOrNull(q.get("from")),
                    parseTimeOrNull(q.get("to")),
                    parseInt(q.get("page")),
                    parseInt(q.get("size")));
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AdminService.AdminException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("审计检索未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    public void listConfigs(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            Map<String, Object> data = service.listConfigs(AuthContext.current(ctx));
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AdminService.AdminException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("配置查询未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    public void updateConfig(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            Matcher m = Pattern.compile("^/api/v1/admin/configs/([^/]+)$")
                    .matcher(path(req.uri()));
            if (!m.matches()) {
                throw new AdminService.AdminException(
                        AdminService.ERR_BAD_REQUEST, "路径不匹配");
            }
            String key = java.net.URLDecoder.decode(m.group(1), java.nio.charset.StandardCharsets.UTF_8);
            JsonNode body = JSON.readTree(req.content().toString(CharsetUtil.UTF_8));
            Map<String, Object> data = service.updateConfig(AuthContext.current(ctx), key,
                    body.path("value").asText(null));
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AdminService.AdminException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("配置更新未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    private static String path(String uri) {
        int i = uri.indexOf(63);
        return i < 0 ? uri : uri.substring(0, i);
    }

    private static Map<String, String> query(String uri) {
        int i = uri.indexOf(63);
        Map<String, String> out = new LinkedHashMap<>();
        if (i < 0) {
            return out;
        }
        for (String kv : uri.substring(i + 1).split("&")) {
            int j = kv.indexOf(61);
            if (j > 0) {
                out.put(kv.substring(0, j), kv.substring(j + 1));
            }
        }
        return out;
    }

    /** 读 JSON 请求体（空体视为空对象）。 */
    private static Map<String, Object> readJsonObject(FullHttpRequest req) {
        String raw = req.content().toString(CharsetUtil.UTF_8);
        if (raw == null || raw.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return JSON.readValue(raw, Map.class);
        } catch (Exception e) {
            throw new AssetExportService.ExportException(
                    AssetExportService.ERR_BAD_REQUEST, "请求体非法 JSON");
        }
    }

    /** 取字符串字段（缺省 null）。 */
    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Long parseLongOrNull(String v) {
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(v.trim());
        } catch (NumberFormatException e) {
            throw new AdminService.AdminException(AdminService.ERR_BAD_REQUEST, "非法 id: " + v);
        }
    }

    /** 时间窗参数（UTC ISO-8601，如 2026-12-08T00:00:00；非法即 2001 显式失败）。 */
    private static java.time.LocalDateTime parseTimeOrNull(String v) {
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return java.time.LocalDateTime.parse(v.trim());
        } catch (RuntimeException e) {
            throw new AdminService.AdminException(AdminService.ERR_BAD_REQUEST,
                    "非法时间（ISO-8601 UTC）: " + v);
        }
    }

    private static int parseInt(String v) {
        try {
            return v == null || v.isBlank() ? 1 : Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private static HttpResponseStatus statusFor(String code) {
        return switch (code) {
            case "2001" -> HttpResponseStatus.BAD_REQUEST;
            case "3005" -> HttpResponseStatus.CONFLICT;
            case "4002", "4004", "4005", "4008" -> HttpResponseStatus.NOT_FOUND;
            case "5002" -> HttpResponseStatus.BAD_GATEWAY;
            case "1006" -> HttpResponseStatus.FORBIDDEN;
            default -> HttpResponseStatus.BAD_REQUEST;
        };
    }

    private static Map<String, Object> envelope(String code, String message, Object data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("message", message);
        m.put("data", data);
        return m;
    }

    private static void writeJson(ChannelHandlerContext ctx, HttpResponseStatus status, Object body) {
        try {
            byte[] bytes = JSON.writeValueAsBytes(body);
            FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status,
                    Unpooled.copiedBuffer(bytes));
            resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=utf-8");
            resp.headers().set(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
            ctx.writeAndFlush(resp);
        } catch (Exception e) {
            LOG.error("管理响应写回失败", e);
        }
    }
}
