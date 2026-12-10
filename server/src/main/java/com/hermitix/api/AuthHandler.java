package com.hermitix.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.databind.SerializationFeature;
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
 * 认证端点 HTTP handler（M0，TASK-005）。
 *
 * <p>契约（20 §四 4.1~4.3 字段级）：请求 JSON 解析 → AuthService 领域调用 →
 * 统一信封 {code, message, data} 写出（Jackson）。Bearer 鉴权（ logout/password）从
 * Authorization 头取 token。M0 先不引入独立安全拦截器（filter 链随 M2 端点族统一建设）。
 */
public final class AuthHandler {

    private static final Logger LOG = LoggerFactory.getLogger(AuthHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final Pattern BEARER = Pattern.compile("^Bearer\\s+(.+)$", Pattern.CASE_INSENSITIVE);

    private final AuthService auth;

    public AuthHandler(AuthService auth) {
        this.auth = auth;
    }

    /** POST /api/v1/auth/login（免鉴权端点）。 */
    public void login(FullHttpRequest req, ChannelHandlerContext ctx) {
        Map<String, Object> body = readJson(req);
        String username = str(body.get("username"));
        String password = str(body.get("password"));
        String clientInfo = str(body.get("client_info"));
        try {
            Map<String, Object> data = auth.login(username, password, clientInfo);
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (AuthService.AuthException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    /** POST /api/v1/auth/logout（Bearer）。 */
    public void logout(FullHttpRequest req, ChannelHandlerContext ctx) {
        String token = bearer(req);
        try {
            auth.logout(token);
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", null));
        } catch (AuthService.AuthException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    /** POST /api/v1/auth/password（Bearer）。 */
    public void changePassword(FullHttpRequest req, ChannelHandlerContext ctx) {
        String token = bearer(req);
        Map<String, Object> body = readJson(req);
        try {
            auth.changePassword(token, str(body.get("old_password")), str(body.get("new_password")));
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", null));
        } catch (AuthService.AuthException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        }
    }

    /** 注册三端点到契约表（R7：契约表集中登记，漂移复评触发源）。 */
    public static void register(HttpRouter router, AuthService auth) {
        AuthHandler h = new AuthHandler(auth);
        router.register(new HttpRouter.RouteMeta("/api/v1/auth/login", "POST", false,
                "username/password", "token+expire_at+user", "1001/1002/1003/2001"),
                h::login);
        router.register(new HttpRouter.RouteMeta("/api/v1/auth/logout", "POST", true,
                "Bearer Token", "null", "1004/1005"),
                h::logout);
        router.register(new HttpRouter.RouteMeta("/api/v1/auth/password", "POST", true,
                "Bearer Token + old_password/new_password", "null", "1001/1004/1005/2001"),
                h::changePassword);
    }

    // ---------- internals ----------

    static Map<String, Object> envelope(String code, String message, Object data) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("code", code);
        env.put("message", message);
        env.put("data", data);
        return env;
    }

    /** 错误码→HTTP 状态（4xx 客户端类：2001/1001 系请求或凭据问题）。 */
    static HttpResponseStatus statusFor(String code) {
        return switch (code) {
            case "1002", "1003", "1001", "1004", "1005", "2001" -> HttpResponseStatus.UNAUTHORIZED;
            default -> HttpResponseStatus.BAD_REQUEST;
        };
    }

    static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    static String bearer(FullHttpRequest req) {
        String auth = req.headers().get(HttpHeaderNames.AUTHORIZATION);
        if (auth == null) {
            return null;
        }
        Matcher m = BEARER.matcher(auth);
        return m.matches() ? m.group(1) : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readJson(FullHttpRequest req) {
        String raw = req.content().toString(StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            return new HashMap<>();
        }
        try {
            return JSON.readValue(raw, Map.class);
        } catch (Exception e) {
            throw new AuthService.AuthException(AuthService.ERR_BAD_REQUEST, "请求体不是合法 JSON");
        }
    }

    static void writeJson(ChannelHandlerContext ctx, HttpResponseStatus status, Object body) {
        try {
            byte[] bytes = JSON.writeValueAsBytes(body);
            FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status,
                    Unpooled.copiedBuffer(bytes));
            resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=UTF-8");
            resp.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
            ctx.writeAndFlush(resp);
        } catch (Exception e) {
            LOG.error("响应序列化失败", e);
            ctx.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                    HttpResponseStatus.INTERNAL_SERVER_ERROR));
        }
    }
}