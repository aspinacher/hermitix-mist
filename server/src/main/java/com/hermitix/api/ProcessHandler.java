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

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 处理端点 HTTP handler（TASK-022，M5 F5.1~F5.4；20 §5.4 处理三端点）。
 *
 * <p>GET /api/v1/assets/{assetId}/meta（宽高时长只读；?version_no 可选） /
 * GET .../spec-reports（按版本含未解决拒绝档；?version_no&unresolved=true） /
 * GET .../thumbnail（按规格参数；?version_no&spec=preview|grid，PNG 字节）。
 * meta 与 spec-reports 属 api_key 只读端点族（合同 §5.4）；thumbnail 亦开放（api_key 可调）。
 */
public final class ProcessHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ProcessHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Pattern PATH =
            Pattern.compile("^/api/v1/assets/(\\d+)/(meta|spec-reports|thumbnail)$");

    private final ProcessService service;
    private final ProjectAuthz authz;

    public ProcessHandler(ProcessService service, ProjectAuthz authz) {
        this.service = service;
        this.authz = authz;
    }

    public static void register(HttpRouter router, ProcessService service,
                               ProjectAuthz authz) {
        ProcessHandler h = new ProcessHandler(service, authz);
        router.register(new HttpRouter.RouteMeta("/api/v1/assets/{assetId}/meta", "GET", true, true, true),
                (req, ctx) -> h.meta(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/assets/{assetId}/spec-reports", "GET", true, true, true),
                (req, ctx) -> h.specReports(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/assets/{assetId}/thumbnail", "GET", true, true, true),
                (req, ctx) -> h.thumbnail(req, ctx));
    }

    private long requireProjectId(ChannelHandlerContext ctx) {
        AuthContext auth = AuthContext.current(ctx);
        if (auth == null || auth.projectId() == null) {
            throw new ProcessService.ProcessException(
                    ProcessService.ERR_BAD_REQUEST, "缺少 X-Project-Id（project_id 隔离强制）");
        }
        return auth.projectId();
    }

    public void meta(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            Matcher m = PATH.matcher(path(req.uri()));
            if (!m.matches() || !"meta".equals(m.group(2))) {
                throw new ProcessService.ProcessException(
                        ProcessService.ERR_ASSET_NOT_FOUND, "路径不匹配");
            }
            authz.requireMemberOrSysAdmin(AuthContext.current(ctx), projectId);
            long assetId = Long.parseLong(m.group(1));
            Map<String, String> q = query(req.uri());
            Map<String, Object> data = service.meta(projectId, assetId,
                    intOrNull(q.get("version_no")));
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (ProcessService.ProcessException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("meta 未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    public void specReports(FullHttpRequest req, ChannelHandlerContext ctx) {
        LOG.info("spec-reports enter");
        long projectId = requireProjectId(ctx);
        try {
            Matcher m = PATH.matcher(path(req.uri()));
            if (!m.matches() || !"spec-reports".equals(m.group(2))) {
                throw new ProcessService.ProcessException(
                        ProcessService.ERR_ASSET_NOT_FOUND, "路径不匹配");
            }
            authz.requireMemberOrSysAdmin(AuthContext.current(ctx), projectId);
            long assetId = Long.parseLong(m.group(1));
            Map<String, String> q = query(req.uri());
            boolean unresolvedOnly = "true".equalsIgnoreCase(q.getOrDefault("unresolved", "false"));
            Map<String, Object> data = service.specReports(projectId, assetId,
                    intOrNull(q.get("version_no")), unresolvedOnly);
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (ProcessService.ProcessException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("spec-reports 未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    public void thumbnail(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            Matcher m = PATH.matcher(path(req.uri()));
            if (!m.matches() || !"thumbnail".equals(m.group(2))) {
                throw new ProcessService.ProcessException(
                        ProcessService.ERR_ASSET_NOT_FOUND, "路径不匹配");
            }
            authz.requireMemberOrSysAdmin(AuthContext.current(ctx), projectId);
            long assetId = Long.parseLong(m.group(1));
            Map<String, String> q = query(req.uri());
            Map<String, Object> data = service.thumbnail(projectId, assetId,
                    intOrNull(q.get("version_no")), q.get("spec"));
            // data.content 为 base64——解码后直接回 PNG 字节
            String b64 = String.valueOf(data.get("content"));
            byte[] png = Base64.getDecoder().decode(b64);
            writeBytes(ctx, png, String.valueOf(data.get("spec")));
        } catch (ProcessService.ProcessException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("thumbnail 未处理异常", ex);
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

    private static Integer intOrNull(String v) {
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new ProcessService.ProcessException(
                    ProcessService.ERR_BAD_REQUEST, "version_no 须为正整数");
        }
    }

    private static HttpResponseStatus statusFor(String code) {
        return switch (code) {
            case "2001" -> HttpResponseStatus.BAD_REQUEST;
            case "3001" -> HttpResponseStatus.BAD_REQUEST;
            case "4002", "4004" -> HttpResponseStatus.NOT_FOUND;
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

    private static void writeBytes(ChannelHandlerContext ctx, byte[] bytes, String spec) {
        FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                HttpResponseStatus.OK, Unpooled.copiedBuffer(bytes));
        resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "image/png");
        resp.headers().set(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
        resp.headers().set("X-Thumb-Spec", spec);
        ctx.writeAndFlush(resp);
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
            LOG.error("处理响应写回失败", e);
        }
    }
}