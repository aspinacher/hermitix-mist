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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 上传链路端点 HTTP handler（TASK-018，M3 F3.1；20 §5.3 四端点）。
 *
 * <p>POST /api/v1/uploads/prechecks（initiate）/ GET /api/v1/uploads/{taskId} /
 * PUT /api/v1/uploads/{taskId}/chunks/{index}（裸块字节）/ POST /api/v1/uploads/{taskId}/complete。
 * 全族 authRequired=true + requiresProject=true（project_id 隔离强制）。
 */
public final class UploadHandler {

    private static final Logger LOG = LoggerFactory.getLogger(UploadHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private static final Pattern TASK_PATH =
            Pattern.compile("^/api/v1/uploads/(\\d+)(?:/(complete|chunks/(\\d+)))?$");

    private final UploadService service;

    public UploadHandler(UploadService service) {
        this.service = service;
    }

    public static void register(HttpRouter router, UploadService service) {
        UploadHandler h = new UploadHandler(service);
        // TASK-032：上传预检端点对齐契约权威路径（20 §5.3 / 01 §5.3：POST /api/v1/uploads/prechecks）
        router.register(new HttpRouter.RouteMeta("/api/v1/uploads/prechecks", "POST", true, false, true),
                (req, ctx) -> h.initiate(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/uploads/{taskId}", "GET", true, false, true),
                (req, ctx) -> h.getTask(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/uploads/{taskId}/chunks/{index}", "PUT", true, false, true),
                (req, ctx) -> h.putChunk(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/uploads/{taskId}/complete", "POST", true, false, true),
                (req, ctx) -> h.complete(req, ctx));
    }

    private long requireProjectId(ChannelHandlerContext ctx) {
        AuthContext auth = AuthContext.current(ctx);
        if (auth == null || auth.projectId() == null) {
            throw new UploadService.UploadException(
                    UploadService.ERR_BAD_REQUEST, "缺少 X-Project-Id（project_id 隔离强制）");
        }
        return auth.projectId();
    }

    public void initiate(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            Map<String, Object> body = readJson(req);
            Object cat = body.get("category_id");
            Map<String, Object> data = service.initiate(AuthContext.current(ctx), projectId,
                    cat == null ? 0L : Long.valueOf(String.valueOf(cat)),
                    str(body.get("name")),
                    str(body.get("sha256")),
                    longOf(body.get("size")));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (UploadService.UploadException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void getTask(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            long taskId = taskIdOf(req.uri());
            writeJson(ctx, req, HttpResponseStatus.OK,
                    envelope("0", "ok", service.getTask(AuthContext.current(ctx), taskId)));
        } catch (UploadService.UploadException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void putChunk(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            Matcher m = TASK_PATH.matcher(path(req.uri()));
            if (!m.matches() || m.group(2) == null) {
                throw new UploadService.UploadException(
                        UploadService.ERR_TASK_NOT_FOUND, "上传任务不存在");
            }
            long taskId = Long.parseLong(m.group(1));
            int index = Integer.parseInt(m.group(3));
            byte[] data = new byte[req.content().readableBytes()];
            req.content().readBytes(data);
            Map<String, Object> out = service.putChunk(AuthContext.current(ctx), taskId, index, data);
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", out));
        } catch (UploadService.UploadException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void complete(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            long taskId = taskIdOf(req.uri());
            writeJson(ctx, req, HttpResponseStatus.OK,
                    envelope("0", "ok", service.complete(AuthContext.current(ctx), taskId)));
        } catch (UploadService.UploadException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    private static long taskIdOf(String uri) {
        Matcher m = TASK_PATH.matcher(path(uri));
        if (!m.matches()) {
            throw new UploadService.UploadException(
                    UploadService.ERR_TASK_NOT_FOUND, "上传任务不存在");
        }
        return Long.parseLong(m.group(1));
    }

    private static String path(String uri) {
        int q = uri.indexOf(63);
        return q >= 0 ? uri.substring(0, q) : uri;
    }

    private static long longOf(Object o) {
        if (o == null) {
            return 0L;
        }
        try {
            return Long.valueOf(String.valueOf(o));
        } catch (NumberFormatException e) {
            return 0L;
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
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("code", code);
        env.put("message", message);
        env.put("data", data);
        return env;
    }

    static HttpResponseStatus statusFor(String code) {
        return switch (code) {
            case "1006" -> HttpResponseStatus.FORBIDDEN;
            case "3004" -> HttpResponseStatus.CONFLICT;
            case "4002", "4006" -> HttpResponseStatus.NOT_FOUND;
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
            LOG.error("上传端点响应写出失败: {}", ex.toString());
        }
    }
}