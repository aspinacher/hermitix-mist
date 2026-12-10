package com.hermitix.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hermitix.net.AuthContext;
import com.hermitix.net.HttpRouter;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 项目端点族 HTTP handler（TASK-015，M2 八端点，20 §5.2）。
 *
 * <p>鉴权由 {@link com.hermitix.net.AuthFilter} 前置完成（Bearer 会话上下文挂 channel 属性）；
 * 本族全部 authRequired=true + requiresProject=true（project_id 隔离强制）。
 * api_key 不放行（写端点族 + 项目管理属会话语义）。
 */
public final class ProjectHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ProjectHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** /api/v1/projects/{projectId}/... 路径段解析（{projectId} 为数字）。 */
    private static final Pattern PROJECT_PATH =
            Pattern.compile("^/api/v1/projects/(\\d+)(?:/(archive|members)(?:/(\\d+))?)?$");

    private final ProjectService projects;

    public ProjectHandler(ProjectService projects) {
        this.projects = projects;
    }

    /** 注册八端点（R7 契约表集中登记；20 §5.2）。 */
    public static void register(HttpRouter router, ProjectService service) {
        ProjectHandler handler = new ProjectHandler(service);
        router.register(new HttpRouter.RouteMeta("/api/v1/projects", "POST", true, false, false),
                (req, ctx) -> handler.create(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/projects", "GET", true, false, false),
                (req, ctx) -> handler.list(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/projects/{projectId}", "PUT", true, false, true),
                (req, ctx) -> handler.update(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/projects/{projectId}/archive", "POST", true, false, true),
                (req, ctx) -> handler.archive(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/projects/{projectId}/members", "GET", true, false, true),
                (req, ctx) -> handler.members(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/projects/{projectId}/members", "POST", true, false, true),
                (req, ctx) -> handler.addMember(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/projects/{projectId}/members/{userId}", "PUT", true, false, true),
                (req, ctx) -> handler.changeRole(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/projects/{projectId}/members/{userId}", "DELETE", true, false, true),
                (req, ctx) -> handler.removeMember(req, ctx));
    }
    // ---- 分发入口（路径含 {projectId} 子资源） ----



    // ---- 各端点实现 ----

    public void create(FullHttpRequest req, ChannelHandlerContext ctx) {
        AuthContext auth = requireAuth(ctx);
        Map<String, Object> body = readJson(req);
        String name = str(body.get("name"));
        String description = str(body.get("description"));
        Object admin = body.get("admin_user_id");
        Long adminUserId = admin == null ? null : Long.valueOf(String.valueOf(admin));
        try {
            Map<String, Object> data = projects.create(auth, name, description, adminUserId);
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (ProjectService.ProjectException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void list(FullHttpRequest req, ChannelHandlerContext ctx) {
        AuthContext auth = requireAuth(ctx);
        int page = parseInt(queryParam(req.uri(), "page"), 1);
        int size = parseInt(queryParam(req.uri(), "size"), 20);
        try {
            Map<String, Object> data = projects.list(auth, page, size);
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (ProjectService.ProjectException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    private static long projectIdOf(FullHttpRequest req) {
        Matcher m = PROJECT_PATH.matcher(normalizePath(req.uri()));
        if (!m.matches()) {
            throw new ProjectService.ProjectException(ProjectService.ERR_PROJECT_NOT_FOUND, "项目不存在");
        }
        return Long.parseLong(m.group(1));
    }

    private static String userIdSegOf(FullHttpRequest req) {
        Matcher m = PROJECT_PATH.matcher(normalizePath(req.uri()));
        return m.matches() ? m.group(3) : null;
    }

    public void update(FullHttpRequest req, ChannelHandlerContext ctx) {
        AuthContext auth = requireAuth(ctx);
        try {
            Map<String, Object> body = readJson(req);
            Object guest = body.get("guest_download_enabled");
            Map<String, Object> data = projects.updateSettings(auth, projectIdOf(req),
                    str(body.get("name")), str(body.get("description")),
                    guest == null ? null : Integer.valueOf(String.valueOf(guest)));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (ProjectService.ProjectException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void archive(FullHttpRequest req, ChannelHandlerContext ctx) {
        AuthContext auth = requireAuth(ctx);
        try {
            projects.archive(auth, projectIdOf(req));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", null));
        } catch (ProjectService.ProjectException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void members(FullHttpRequest req, ChannelHandlerContext ctx) {
        AuthContext auth = requireAuth(ctx);
        try {
            writeJson(ctx, req, HttpResponseStatus.OK,
                    envelope("0", "ok", projects.members(auth, projectIdOf(req))));
        } catch (ProjectService.ProjectException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void addMember(FullHttpRequest req, ChannelHandlerContext ctx) {
        AuthContext auth = requireAuth(ctx);
        try {
            Map<String, Object> body = readJson(req);
            Object uid = body.get("user_id");
            projects.addMember(auth, projectIdOf(req),
                    uid == null ? null : Long.valueOf(String.valueOf(uid)), str(body.get("role")));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", null));
        } catch (ProjectService.ProjectException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void changeRole(FullHttpRequest req, ChannelHandlerContext ctx) {
        AuthContext auth = requireAuth(ctx);
        try {
            String seg = userIdSegOf(req);
            if (seg == null) {
                throw new ProjectService.ProjectException(ProjectService.ERR_USER_NOT_FOUND, "userId 缺失");
            }
            Map<String, Object> body = readJson(req);
            projects.changeRole(auth, projectIdOf(req), Long.parseLong(seg), str(body.get("role")));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", null));
        } catch (ProjectService.ProjectException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void removeMember(FullHttpRequest req, ChannelHandlerContext ctx) {
        AuthContext auth = requireAuth(ctx);
        try {
            String seg = userIdSegOf(req);
            if (seg == null) {
                throw new ProjectService.ProjectException(ProjectService.ERR_USER_NOT_FOUND, "userId 缺失");
            }
            projects.removeMember(auth, projectIdOf(req), Long.parseLong(seg));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", null));
        } catch (ProjectService.ProjectException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }
    // ---- 工具 ----

    private AuthContext requireAuth(ChannelHandlerContext ctx) {
        AuthContext auth = AuthContext.current(ctx);
        if (auth == null) {
            throw new IllegalStateException("AuthFilter 未挂上下文（路由表配错？）");
        }
        return auth;
    }

    static String normalizePath(String uri) {
        int q = uri.indexOf('?');
        return q >= 0 ? uri.substring(0, q) : uri;
    }

    static String queryParam(String uri, String key) {
        int q = uri.indexOf('?');
        if (q < 0) {
            return null;
        }
        for (String pair : uri.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                return pair.substring(eq + 1);
            }
        }
        return null;
    }

    static int parseInt(String raw, int dft) {
        if (raw == null || raw.isBlank()) {
            return dft;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return dft;
        }
    }

    static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> readJson(FullHttpRequest req) {
        String raw = req.content().toString(StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            return new HashMap<>();
        }
        try {
            return JSON.readValue(raw, Map.class);
        } catch (Exception e) {
            return new HashMap<>();
        }
    }

    static Map<String, Object> envelope(String code, String message, Object data) {
        Map<String, Object> env = new java.util.LinkedHashMap<>();
        env.put("code", code);
        env.put("message", message);
        env.put("data", data);
        return env;
    }

    static HttpResponseStatus statusFor(String code) {
        return switch (code) {
            case "1006" -> HttpResponseStatus.FORBIDDEN;
            case "3004", "3001" -> HttpResponseStatus.CONFLICT;
            case "4001", "4005" -> HttpResponseStatus.NOT_FOUND;
            default -> HttpResponseStatus.BAD_REQUEST;
        };
    }

    private void reject(ChannelHandlerContext ctx, FullHttpRequest req,
                        HttpResponseStatus status, String code, String message) {
        writeJson(ctx, req, status, envelope(code, message, null));
    }

    private void writeJson(ChannelHandlerContext ctx, FullHttpRequest req,
                           HttpResponseStatus status, Object body) {
        try {
            byte[] bytes = JSON.writeValueAsBytes(body);
            FullHttpResponse resp = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, status,
                    Unpooled.copiedBuffer(bytes));
            resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=UTF-8");
            resp.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, resp.content().readableBytes());
            if (HttpHeaderValues.KEEP_ALIVE.contentEquals(req.headers().get(HttpHeaderNames.CONNECTION))) {
                resp.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
            }
            ctx.writeAndFlush(resp);
        } catch (Exception ex) {
            LOG.error("项目端点响应写出失败: {}", ex.toString());
        }
    }
}