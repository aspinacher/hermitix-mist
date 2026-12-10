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
 * 目录/标签端点族 HTTP handler（TASK-016，M3 F3.6；20 §5.3 七端点）。
 *
 * <p>鉴权由 AuthFilter 前置完成；本族全部 authRequired=true + requiresProject=true
 * （category/tag 均按项目隔离——X-Project-Id 强制）。api_key 不放行（会话语义端点族）。
 */
public final class CategoryTagHandler {

    private static final Logger LOG = LoggerFactory.getLogger(CategoryTagHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** /api/v1/categories/{categoryId} 或 /api/v1/tags/{tagId}。 */
    private static final Pattern CATEGORY_PATH =
            Pattern.compile("^/api/v1/categories/(\\d+)$");
    private static final Pattern TAG_PATH =
            Pattern.compile("^/api/v1/tags/(\\d+)$");

    private final CategoryTagService service;

    public CategoryTagHandler(CategoryTagService service) {
        this.service = service;
    }

    /** 注册七端点（R7 契约表集中登记；20 §5.3）。 */
    public static void register(HttpRouter router, CategoryTagService service) {
        CategoryTagHandler h = new CategoryTagHandler(service);
        router.register(new HttpRouter.RouteMeta("/api/v1/categories", "POST", true, false, true),
                (req, ctx) -> h.createCategory(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/categories", "GET", true, false, true),
                (req, ctx) -> h.categoryTree(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/categories/{categoryId}", "PUT", true, false, true),
                (req, ctx) -> h.updateCategory(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/categories/{categoryId}", "DELETE", true, false, true),
                (req, ctx) -> h.deleteCategory(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/tags", "POST", true, false, true),
                (req, ctx) -> h.createTag(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/tags", "GET", true, false, true),
                (req, ctx) -> h.tagList(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/tags/{tagId}", "DELETE", true, false, true),
                (req, ctx) -> h.deleteTag(req, ctx));
    }

    private long requireProjectId(ChannelHandlerContext ctx) {
        AuthContext auth = AuthContext.current(ctx);
        if (auth == null) {
            throw new CategoryTagService.CategoryTagException(
                    CategoryTagService.ERR_BAD_REQUEST, "鉴权上下文缺失（X-Project-Id 未过过滤器？）");
        }
        if (auth.projectId() == null) {
            throw new CategoryTagService.CategoryTagException(
                    CategoryTagService.ERR_BAD_REQUEST, "缺少 X-Project-Id（project_id 隔离强制）");
        }
        return auth.projectId();
    }

    public void createCategory(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            Map<String, Object> body = readJson(req);
            Object parent = body.get("parent_id");
            Map<String, Object> data = service.createCategory(AuthContext.current(ctx), projectId,
                    parent == null || String.valueOf(parent).isBlank() ? null
                            : Long.valueOf(String.valueOf(parent)),
                    str(body.get("name")));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (CategoryTagService.CategoryTagException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void categoryTree(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            writeJson(ctx, req, HttpResponseStatus.OK,
                    envelope("0", "ok", service.categoryTree(AuthContext.current(ctx), projectId)));
        } catch (CategoryTagService.CategoryTagException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void updateCategory(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            Matcher m = CATEGORY_PATH.matcher(path(req.uri()));
            if (!m.matches()) {
                throw new CategoryTagService.CategoryTagException(
                        CategoryTagService.ERR_CATEGORY_NOT_FOUND, "目录不存在");
            }
            long categoryId = Long.parseLong(m.group(1));
            Map<String, Object> body = readJson(req);
            Object parent = body.get("parent_id");
            Map<String, Object> data = service.updateCategory(AuthContext.current(ctx), projectId,
                    categoryId,
                    parent == null || String.valueOf(parent).isBlank() ? null
                            : Long.valueOf(String.valueOf(parent)),
                    str(body.get("name")));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (CategoryTagService.CategoryTagException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void deleteCategory(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            Matcher m = CATEGORY_PATH.matcher(path(req.uri()));
            if (!m.matches()) {
                throw new CategoryTagService.CategoryTagException(
                        CategoryTagService.ERR_CATEGORY_NOT_FOUND, "目录不存在");
            }
            service.deleteCategory(AuthContext.current(ctx), projectId, Long.parseLong(m.group(1)));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", null));
        } catch (CategoryTagService.CategoryTagException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void createTag(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            Map<String, Object> body = readJson(req);
            Map<String, Object> data = service.createTag(AuthContext.current(ctx), projectId,
                    str(body.get("name")));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (CategoryTagService.CategoryTagException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void tagList(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            writeJson(ctx, req, HttpResponseStatus.OK,
                    envelope("0", "ok", service.tagList(AuthContext.current(ctx), projectId)));
        } catch (CategoryTagService.CategoryTagException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void deleteTag(FullHttpRequest req, ChannelHandlerContext ctx) {
        long projectId = requireProjectId(ctx);
        try {
            Matcher m = TAG_PATH.matcher(path(req.uri()));
            if (!m.matches()) {
                throw new CategoryTagService.CategoryTagException(
                        CategoryTagService.ERR_TAG_NOT_FOUND, "标签不存在");
            }
            service.deleteTag(AuthContext.current(ctx), projectId, Long.parseLong(m.group(1)));
            writeJson(ctx, req, HttpResponseStatus.OK, envelope("0", "ok", null));
        } catch (CategoryTagService.CategoryTagException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (ProjectAuthz.AuthException ex) {
            writeJson(ctx, req, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    // ---- 工具（与 ProjectHandler 同源） ----

    private static String path(String uri) {
        int q = uri.indexOf('?');
        return q >= 0 ? uri.substring(0, q) : uri;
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
            case "3001", "3004" -> HttpResponseStatus.CONFLICT;
            case "4003", "4007" -> HttpResponseStatus.NOT_FOUND;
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
            LOG.error("目录标签端点响应写出失败: {}", ex.toString());
        }
    }
}