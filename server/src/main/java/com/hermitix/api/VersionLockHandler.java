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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 版本与锁定端点 HTTP handler（TASK-019，M4 F4.1/F4.3/F4.5；20 §5.3 四端点）。
 *
 * <p>GET /api/v1/assets/{assetId}/versions（分页） /
 * POST .../versions/{versionNo}/rollback / PUT .../lock / DELETE .../lock。
 * 全族 authRequired=true + requiresProject=true。
 */
public final class VersionLockHandler {

    private static final Logger LOG = LoggerFactory.getLogger(VersionLockHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    /** {assetId} + versions(/{versionNo}(/rollback)?)? | lock */
    private static final Pattern PATH =
            Pattern.compile("^/api/v1/assets/(\\d+)(?:/versions(?:/(\\d+)(?:/rollback)?)?|/lock)?$");

    private final VersionLockService service;

    public VersionLockHandler(VersionLockService service) {
        this.service = service;
    }

    public static void register(HttpRouter router, VersionLockService service) {
        VersionLockHandler h = new VersionLockHandler(service);
        router.register(new HttpRouter.RouteMeta("/api/v1/assets/{assetId}/versions", "GET", true, false, true),
                (req, ctx) -> h.versions(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/assets/{assetId}/versions/{versionNo}/rollback", "POST", true, false, true),
                (req, ctx) -> h.rollback(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/assets/{assetId}/lock", "PUT", true, false, true),
                (req, ctx) -> h.lock(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/assets/{assetId}/lock", "DELETE", true, false, true),
                (req, ctx) -> h.unlock(req, ctx));
    }

    private long requireProjectId(ChannelHandlerContext ctx) {
        AuthContext auth = AuthContext.current(ctx);
        if (auth == null || auth.projectId() == null) {
            throw new VersionLockService.VersionLockException(
                    VersionLockService.ERR_BAD_REQUEST, "缺少 X-Project-Id（project_id 隔离强制）");
        }
        return auth.projectId();
    }

    private long[] segments(String uri) {
        Matcher m = PATH.matcher(path(uri));
        if (!m.matches()) {
            throw new VersionLockService.VersionLockException(
                    VersionLockService.ERR_ASSET_NOT_FOUND, "素材不存在");
        }
        long assetId = Long.parseLong(m.group(1));
        long versionNo = m.group(2) == null ? 0L : Long.parseLong(m.group(2));
        return new long[]{assetId, versionNo};
    }

    public void versions(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            long assetId = segments(req.uri())[0];
            Map<String, String> q = query(req.uri());
            Map<String, Object> data = service.versionHistory(AuthContext.current(ctx), projectId,
                    assetId, parseInt(q.get("page")), parseInt(q.get("size")));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (VersionLockService.VersionLockException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void rollback(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            long[] seg = segments(req.uri());
            if (seg[1] <= 0) {
                throw new VersionLockService.VersionLockException(
                        VersionLockService.ERR_VERSION_NOT_FOUND, "版本不存在");
            }
            Map<String, Object> data = service.rollback(AuthContext.current(ctx), projectId,
                    seg[0], (int) seg[1]);
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (VersionLockService.VersionLockException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void lock(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            long assetId = segments(req.uri())[0];
            writeJson(ctx, req, HttpResponseStatus.OK,
                    envelope("0", "ok", service.lock(AuthContext.current(ctx), projectId, assetId)));
        } catch (VersionLockService.VersionLockException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void unlock(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            long assetId = segments(req.uri())[0];
            service.unlock(AuthContext.current(ctx), projectId, assetId);
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", null));
        } catch (VersionLockService.VersionLockException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    // ---- 工具 ----

    private static String path(String uri) {
        int q = uri.indexOf(63);
        return q >= 0 ? uri.substring(0, q) : uri;
    }

    private static Map<String, String> query(String uri) {
        Map<String, String> out = new java.util.HashMap<>();
        int q = uri.indexOf(63);
        if (q < 0) {
            return out;
        }
        for (String pair : uri.substring(q + 1).split("&")) {
            int eq = pair.indexOf(61);
            if (eq > 0) {
                out.put(pair.substring(0, eq), pair.substring(eq + 1));
            }
        }
        return out;
    }

    private static int parseInt(String s) {
        if (s == null || s.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static Map<String, Object> envelope(String code, String message, Object data) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("code", code);
        env.put("message", message);
        env.put("data", data);
        return env;
    }

    static HttpResponseStatus statusFor(String code) {
        return switch (code) {
            case "1006" -> HttpResponseStatus.FORBIDDEN;
            case "3002", "3005", "3007" -> HttpResponseStatus.CONFLICT;
            case "4002", "4004" -> HttpResponseStatus.NOT_FOUND;
            default -> HttpResponseStatus.BAD_REQUEST;
        };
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
            LOG.error("版本锁定端点响应写出失败: {}", ex.toString());
        }
    }
}