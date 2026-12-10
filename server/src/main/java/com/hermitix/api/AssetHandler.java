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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 素材端点族 HTTP handler（TASK-017，M3 F3.2/F3.3/F3.5/F3.7；20 §5.3 五端点）。
 *
 * <p>鉴权由 AuthFilter 前置完成；全族 authRequired=true + requiresProject=true。
 * api_key 只读端点族的放行随 TASK-021 下载族统一标注（本期 assets 族不开放 api_key）。
 */
public final class AssetHandler {

    private static final Logger LOG = LoggerFactory.getLogger(AssetHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private static final Pattern ASSET_PATH =
            Pattern.compile("^/api/v1/assets/(\\d+)(?:/restore)?$");

    private final AssetService service;

    public AssetHandler(AssetService service) {
        this.service = service;
    }

    /** 注册五端点（R7 契约表）。 */
    public static void register(HttpRouter router, AssetService service) {
        AssetHandler h = new AssetHandler(service);
        router.register(new HttpRouter.RouteMeta("/api/v1/assets", "GET", true, false, true),
                (req, ctx) -> h.list(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/assets/batch", "POST", true, false, true),
                (req, ctx) -> h.batch(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/assets/{assetId}", "GET", true, false, true),
                (req, ctx) -> h.detail(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/assets/{assetId}", "PUT", true, false, true),
                (req, ctx) -> h.update(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/assets/{assetId}", "DELETE", true, false, true),
                (req, ctx) -> h.softDelete(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/assets/{assetId}/restore", "POST", true, false, true),
                (req, ctx) -> h.restore(req, ctx));
    }

    private long requireProjectId(ChannelHandlerContext ctx) {
        AuthContext auth = AuthContext.current(ctx);
        if (auth == null || auth.projectId() == null) {
            throw new AssetService.AssetServiceException(
                    AssetService.ERR_BAD_REQUEST, "缺少 X-Project-Id（project_id 隔离强制）");
        }
        return auth.projectId();
    }

    public void list(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            Map<String, String> q = query(req.uri());
            AssetService.AssetFilter filter = new AssetService.AssetFilter(
                    parseLong(q.get("categoryId")),
                    q.get("type"),
                    q.get("status"),
                    q.get("kw"),
                    parseLong(q.get("tagId")),
                    parseIntOrNull(q.get("licenseExpireInDays")), q.get("sort"));
            Map<String, Object> data = service.list(AuthContext.current(ctx), projectId, filter,
                    parseInt(q.get("page")), parseInt(q.get("size")));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AssetService.AssetServiceException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    /** TASK-028：批量操作（move/tag/delete；逐项报告部分失败）。 */
    public void batch(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            Map<String, Object> body = readJson(req);
            String action = str(body.get("action"));
            List<Long> ids = toLongList(body.get("asset_ids"));
            Object cat = body.get("category_id");
            Object tag = body.get("tag_id");
            Map<String, Object> data = service.batch(AuthContext.current(ctx), projectId, action, ids,
                    cat == null ? null : Long.valueOf(String.valueOf(cat)),
                    tag == null ? null : Long.valueOf(String.valueOf(tag)));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AssetService.AssetServiceException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), ex.data()));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }
    public void detail(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            long assetId = assetIdOf(req.uri());
            Map<String, Object> data = service.detail(AuthContext.current(ctx), projectId, assetId);
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AssetService.AssetServiceException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void update(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            long assetId = assetIdOf(req.uri());
            Map<String, Object> body = readJson(req);
            Object cat = body.get("category_id");
            Object tagsRaw = body.get("tag_ids");
            List<Long> tagIds = toLongList(tagsRaw);
            Object lsv = body.get("last_seen_version");
            String licSource = str(body.get("license_source"));
            String licType = str(body.get("license_type"));
            java.time.LocalDateTime licExpire = null;
            Object licExpireRaw = body.get("license_expire_at");
            if (licExpireRaw != null && !String.valueOf(licExpireRaw).isBlank()) {
                try {
                    licExpire = java.time.LocalDateTime.parse(String.valueOf(licExpireRaw));
                } catch (java.time.format.DateTimeParseException e) {
                    throw new AssetService.AssetServiceException(AssetService.ERR_BAD_REQUEST, "license_expire_at 须为 ISO-8601（如 2027-12-31T00:00:00）");
                }
            }
            Map<String, Object> data = service.update(AuthContext.current(ctx), projectId, assetId,
                    str(body.get("name")),
                    cat == null ? null : Long.valueOf(String.valueOf(cat)),
                    str(body.get("description")), tagIds,
                    lsv == null ? null : Long.valueOf(String.valueOf(lsv)),
                    licSource, licType, licExpire);
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AssetService.AssetServiceException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), ex.data()));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void softDelete(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            service.softDelete(AuthContext.current(ctx), projectId, assetIdOf(req.uri()));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", null));
        } catch (AssetService.AssetServiceException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void restore(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            service.restore(AuthContext.current(ctx), projectId, assetIdOf(req.uri()));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", null));
        } catch (AssetService.AssetServiceException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    // ---- 工具 ----

    private static long assetIdOf(String uri) {
        Matcher m = ASSET_PATH.matcher(path(uri));
        if (!m.matches()) {
            throw new AssetService.AssetServiceException(
                    AssetService.ERR_ASSET_NOT_FOUND, "素材不存在");
        }
        return Long.parseLong(m.group(1));
    }

    private static String path(String uri) {
        int q = uri.indexOf('?');
        return q >= 0 ? uri.substring(0, q) : uri;
    }

    private static Map<String, String> query(String uri) {
        Map<String, String> out = new HashMap<>();
        int q = uri.indexOf('?');
        if (q < 0) {
            return out;
        }
        for (String pair : uri.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                out.put(pair.substring(0, eq), pair.substring(eq + 1));
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Long> toLongList(Object raw) {
        if (!(raw instanceof List)) {
            return List.of();
        }
        List<Long> out = new ArrayList<>();
        for (Object o : (List<Object>) raw) {
            if (o != null) {
                out.add(Long.valueOf(String.valueOf(o)));
            }
        }
        return out;
    }

    private static Long parseLong(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int parseInt(String s) {
        return parseLong(s) == null ? 0 : parseLong(s).intValue();
    }

    /** 可空整数（缺失=不过滤；parseInt 的 0 语义会误触 filtro，2026-12-07 TASK-017 事故）。 */
    private static Integer parseIntOrNull(String s) {
        Long v = parseLong(s);
        return v == null ? null : v.intValue();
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
            case "3002", "3004", "3005", "3007" -> HttpResponseStatus.CONFLICT;
            case "4002" -> HttpResponseStatus.NOT_FOUND;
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
            LOG.error("素材端点响应写出失败: {}", ex.toString());
        }
    }
}