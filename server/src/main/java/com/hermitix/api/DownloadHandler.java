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
 * 下载端点 HTTP handler（TASK-021，M3 F3.4；20 §5.3 下载三端点）。
 *
 * <p>GET /api/v1/assets/{assetId}/binary（当前版本内容流） /
 * GET .../versions/{versionNo}/content（指定版本流） /
 * POST /api/v1/downloads/batch（批量打包 zip）。
 * 全族 authRequired=true + apiKeyAllowed=true（合同 §5.3「api_key 只读端点族」） +
 * requiresProject=true（batch 也按项目隔离）。
 */
public final class DownloadHandler {

    private static final Logger LOG = LoggerFactory.getLogger(DownloadHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Pattern BINARY =
            Pattern.compile("^/api/v1/assets/(\\d+)/binary$");
    private static final Pattern CONTENT =
            Pattern.compile("^/api/v1/assets/(\\d+)/versions/(\\d+)/content$");
    private static final Pattern BATCH =
            Pattern.compile("^/api/v1/downloads/batch$");

    private final DownloadService service;

    public DownloadHandler(DownloadService service) {
        this.service = service;
    }

    public static void register(HttpRouter router, DownloadService service) {
        DownloadHandler h = new DownloadHandler(service);
        router.register(new HttpRouter.RouteMeta("/api/v1/assets/{assetId}/binary", "GET", true, true, true),
                (req, ctx) -> h.binary(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/assets/{assetId}/versions/{versionNo}/content", "GET", true, true, true),
                (req, ctx) -> h.content(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/downloads/batch", "POST", true, true, true),
                (req, ctx) -> h.batch(req, ctx));
    }

    private long requireProjectId(ChannelHandlerContext ctx) {
        AuthContext auth = AuthContext.current(ctx);
        if (auth == null || auth.projectId() == null) {
            throw new DownloadService.DownloadException(
                    DownloadService.ERR_BAD_REQUEST, "缺少 X-Project-Id（project_id 隔离强制）");
        }
        return auth.projectId();
    }

    public void binary(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            Matcher m = BINARY.matcher(path(req.uri()));
            if (!m.matches()) {
                throw new DownloadService.DownloadException(
                        DownloadService.ERR_ASSET_NOT_FOUND, "路径不匹配");
            }
            long assetId = Long.parseLong(m.group(1));
            DownloadService.DownloadResult r = service.currentBinary(
                    AuthContext.current(ctx), projectId, assetId);
            writeBytes(ctx, r);
        } catch (DownloadService.DownloadException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage()));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage()));
        } catch (Exception ex) {
            LOG.error("下载未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR,
                    envelope("500", "服务内部错误"));
        }
    }

    public void content(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            Matcher m = CONTENT.matcher(path(req.uri()));
            if (!m.matches()) {
                throw new DownloadService.DownloadException(
                        DownloadService.ERR_ASSET_NOT_FOUND, "路径不匹配");
            }
            long assetId = Long.parseLong(m.group(1));
            int versionNo = Integer.parseInt(m.group(2));
            DownloadService.DownloadResult r = service.versionContent(
                    AuthContext.current(ctx), projectId, assetId, versionNo);
            writeBytes(ctx, r);
        } catch (DownloadService.DownloadException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage()));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage()));
        } catch (Exception ex) {
            LOG.error("下载未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR,
                    envelope("500", "服务内部错误"));
        }
    }

    public void batch(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            Matcher m = BATCH.matcher(path(req.uri()));
            if (!m.matches()) {
                throw new DownloadService.DownloadException(
                        DownloadService.ERR_BAD_REQUEST, "路径不匹配");
            }
            JsonNode body = JSON.readTree(req.content().toString(CharsetUtil.UTF_8));
            JsonNode items = body == null ? null : body.get("items");
            if (items == null || !items.isArray() || items.isEmpty()) {
                throw new DownloadService.DownloadException(
                        DownloadService.ERR_BAD_REQUEST, "items 不能为空");
            }
            List<long[]> list = new ArrayList<>();
            for (JsonNode it : items) {
                long aid = it.path("asset_id").isNumber() ? it.get("asset_id").asLong() : 0;
                long vno = it.path("version_no").isNumber() ? it.get("version_no").asLong() : 0;
                list.add(new long[]{aid, vno});
            }
            DownloadService.DownloadResult r = service.batch(
                    AuthContext.current(ctx), projectId, list);
            writeBytes(ctx, r);
        } catch (DownloadService.DownloadException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage()));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage()));
        } catch (Exception ex) {
            LOG.error("批量下载未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR,
                    envelope("500", "服务内部错误"));
        }
    }

    private static String path(String uri) {
        int i = uri.indexOf(63);
        return i < 0 ? uri : uri.substring(0, i);
    }

    private static HttpResponseStatus statusFor(String code) {
        return switch (code) {
            case "2001" -> HttpResponseStatus.BAD_REQUEST;
            case "3006" -> HttpResponseStatus.FORBIDDEN;
            case "4002", "4004" -> HttpResponseStatus.NOT_FOUND;
            case "5002" -> HttpResponseStatus.BAD_GATEWAY;
            case "1006" -> HttpResponseStatus.FORBIDDEN;
            default -> HttpResponseStatus.BAD_REQUEST;
        };
    }

    private static Map<String, Object> envelope(String code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("message", message);
        m.put("data", null);
        return m;
    }

    private static void writeBytes(ChannelHandlerContext ctx,
                                  DownloadService.DownloadResult r) {
        byte[] bytes = r.data() == null ? new byte[0] : r.data();
        FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                HttpResponseStatus.OK, Unpooled.copiedBuffer(bytes));
        resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/octet-stream");
        resp.headers().set(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
        resp.headers().set(HttpHeaderNames.CONTENT_DISPOSITION, "attachment");
        // 原名可能含中文/特殊字符——走自定义头回传，避免 Content-Disposition 编码歧义
        resp.headers().set("X-Asset-Name", r.filename() == null ? "" : r.filename());
        ctx.writeAndFlush(resp);
    }

    private static void writeJson(ChannelHandlerContext ctx, HttpResponseStatus status,
                                 Object body) {
        try {
            byte[] bytes = JSON.writeValueAsBytes(body);
            FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status,
                    Unpooled.copiedBuffer(bytes));
            resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=utf-8");
            resp.headers().set(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
            ctx.writeAndFlush(resp);
        } catch (Exception e) {
            LOG.error("下载响应写回失败", e);
        }
    }
}