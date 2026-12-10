package com.hermitix.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hermitix.net.AuthContext;
import com.hermitix.net.HttpRouter;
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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 审核端点 HTTP handler（TASK-020，M3 F3.10；20 §5.3 审核三端点）。
 *
 * <p>POST /api/v1/assets/{assetId}/review（审核提交） /
 * GET .../reviews（审核记录分页；api_key 只读放行） /
 * GET /api/v1/reviews/pending（待审队列；审核权角色）。
 */
public final class ReviewHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ReviewHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private static final Pattern ASSET_PATH =
            Pattern.compile("^/api/v1/assets/(\\d+)/(review|reviews)$");
    private static final Pattern PENDING =
            Pattern.compile("^/api/v1/reviews/pending$");

    private final ReviewService service;

    public ReviewHandler(ReviewService service) {
        this.service = service;
    }

    public static void register(HttpRouter router, ReviewService service) {
        ReviewHandler h = new ReviewHandler(service);
        router.register(new HttpRouter.RouteMeta("/api/v1/assets/{assetId}/review", "POST", true, false, true),
                (req, ctx) -> h.submit(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/assets/{assetId}/reviews", "GET", true, true, true),
                (req, ctx) -> h.history(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/reviews/pending", "GET", true, true, false),
                (req, ctx) -> h.pending(req, ctx));
    }

    private long requireProjectId(ChannelHandlerContext ctx) {
        AuthContext auth = AuthContext.current(ctx);
        if (auth == null || auth.projectId() == null) {
            throw new ReviewService.ReviewException(
                    ReviewService.ERR_BAD_REQUEST, "缺少 X-Project-Id（project_id 隔离强制）");
        }
        return auth.projectId();
    }

    public void submit(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            Matcher m = ASSET_PATH.matcher(path(req.uri()));
            if (!m.matches() || !"review".equals(m.group(2))) {
                throw new ReviewService.ReviewException(
                        ReviewService.ERR_ASSET_NOT_FOUND, "路径不匹配");
            }
            long assetId = Long.parseLong(m.group(1));
            JsonNode body = JSON.readTree(content(req));
            int versionNo = body.path("version_no").isInt() ? body.get("version_no").asInt() : 0;
            String result = body.path("result").asText("");
            String comment = body.path("comment").asText(null);
            Map<String, Object> data = service.submit(AuthContext.current(ctx), projectId,
                    assetId, versionNo, result, comment,
                    body.has("annotations") && !body.get("annotations").isNull()
                            ? body.get("annotations").toString() : null);
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (ReviewService.ReviewException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("审核提交未处理异常", ex);
            writeJson(ctx, req, HttpResponseStatus.INTERNAL_SERVER_ERROR,
                    envelope("500", "服务内部错误", null));
        }
    }

    public void history(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            Matcher m = ASSET_PATH.matcher(path(req.uri()));
            if (!m.matches() || !"reviews".equals(m.group(2))) {
                throw new ReviewService.ReviewException(
                        ReviewService.ERR_ASSET_NOT_FOUND, "路径不匹配");
            }
            long assetId = Long.parseLong(m.group(1));
            Map<String, String> q = query(req.uri());
            Map<String, Object> data = service.history(AuthContext.current(ctx), projectId,
                    assetId, parseInt(q.get("page")), parseInt(q.get("size")));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (ReviewService.ReviewException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void pending(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            Matcher m = PENDING.matcher(path(req.uri()));
            if (!m.matches()) {
                throw new ReviewService.ReviewException(
                        ReviewService.ERR_BAD_REQUEST, "路径不匹配");
            }
            Map<String, String> q = query(req.uri());
            Map<String, Object> data = service.pending(AuthContext.current(ctx),
                    parseInt(q.get("page")), parseInt(q.get("size")));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (ReviewService.ReviewException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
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

    private static String content(FullHttpRequest req) {
        return req.content().toString(CharsetUtil.UTF_8);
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
            case "3001", "3006" -> HttpResponseStatus.BAD_REQUEST;
            case "4002", "4004" -> HttpResponseStatus.NOT_FOUND;
            case "1006" -> HttpResponseStatus.FORBIDDEN;
            default -> HttpResponseStatus.BAD_REQUEST;
        };
    }

    private static Map<String, Object> envelope(String code, String message,
                                               Map<String, Object> data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("message", message);
        m.put("data", data);
        return m;
    }

    private static void writeJson(ChannelHandlerContext ctx, FullHttpRequest req,
                                 HttpResponseStatus status, Object body) {
        try {
            byte[] bytes = JSON.writeValueAsBytes(body);
            FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status,
                    io.netty.buffer.Unpooled.copiedBuffer(bytes));
            resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=utf-8");
            resp.headers().set(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
            ctx.writeAndFlush(resp);
        } catch (Exception e) {
            LOG.error("审核响应写回失败", e);
        }
    }
}