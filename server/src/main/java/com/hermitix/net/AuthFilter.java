package com.hermitix.net;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hermitix.net.HttpRouter.RouteMeta;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.ReferenceCountUtil;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 鉴权过滤器（TASK-014：M1 权限横切）。
 *
 * <p>管线位置：HttpServerCodec → HttpObjectAggregator → **AuthFilter** → DispatcherHandler。
 * 逐请求：查路由元数据（R7 契约表）→ 免鉴权直通 → 否则解析 Authorization:
 *   - 缺失/畸形 → 1005 未认证（401）
 *   - Bearer hk_<key> → 密钥通道：写方法 1009（403）；路由未声明 apiKeyAllowed → 1006（403）；
 *     否则直通（吊销/过期校验随 TASK-024 查询层落地）
 *   - Bearer <session.token> → 会话通道：resolver 失效 → 1004 会话失效（401）；
 *     成功挂 {@link AuthContext}（userId/username/displayName/globalRole）
 *   - requiresProject 路由强制 X-Project-Id（2001，project_id 隔离强制，01 §5.4）
 *
 * <p>错误响应统一信封 {code, message, data}（与 AuthHandler 同源 Jackson 配置）。
 */
@io.netty.channel.ChannelHandler.Sharable
public final class AuthFilter extends io.netty.channel.ChannelInboundHandlerAdapter {

    /** api_key 明文前缀（20 §3.1/§5.5：签发明文形如 hk_<key>）。 */
    public static final String API_KEY_PREFIX = "hk_";

    /** project 隔离头（M1 端点族全局约定；缺头即 2001）。 */
    public static final String PROJECT_HEADER = "X-Project-Id";

    private static final Pattern BEARER =
            Pattern.compile("^Bearer\\s+(\\S+)$", Pattern.CASE_INSENSITIVE);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpRouter router;
    private final AuthContext.SessionUserResolver resolver;

    public AuthFilter(HttpRouter router, AuthContext.SessionUserResolver resolver) {
        this.router = router;
        this.resolver = resolver;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof FullHttpRequest req) {
            channelRead0(ctx, req);
            return;
        }
        ctx.fireChannelRead(msg);
    }

    private void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
        RouteMeta meta = router.lookup(req.uri(), req.method().name());
        if (meta == null) {
            // 未注册路由：不过鉴权，交 DispatcherHandler 统一 404（不泄漏路由存在性）
            ctx.fireChannelRead(req);
            return;
        }
        if (!meta.authRequired()) {
            ctx.fireChannelRead(req);
            return;
        }
        String authHeader = firstHeader(req, HttpHeaderNames.AUTHORIZATION);
        if (authHeader == null) {
            reject(ctx, req, HttpResponseStatus.UNAUTHORIZED, "1005", "未认证：Authorization 头缺失");
            return;
        }
        Matcher m = BEARER.matcher(authHeader);
        if (!m.matches()) {
            reject(ctx, req, HttpResponseStatus.UNAUTHORIZED, "1005", "未认证：Authorization 头非 Bearer 格式");
            return;
        }
        String token = m.group(1);
        if (token.startsWith(API_KEY_PREFIX)) {
            if (!meta.apiKeyAllowed()) {
                reject(ctx, req, HttpResponseStatus.FORBIDDEN, "1006", "该端点不允许 api_key 通道");
                return;
            }
            if (isWrite(req)) {
                reject(ctx, req, HttpResponseStatus.FORBIDDEN, "1009", "api_key 通道仅可访问只读端点族");
                return;
            }
            ctx.channel().attr(AuthContext.ATTR).set(AuthContext.apiKey(token, null));
            ctx.fireChannelRead(req);
            return;
        }
        AuthContext.SessionIdentity identity = resolver.resolve(token);
        if (identity == null) {
            reject(ctx, req, HttpResponseStatus.UNAUTHORIZED, "1004", "会话失效：Token 不存在/已登出/过期");
            return;
        }
        Long projectId = null;
        if (meta.requiresProject()) {
            String raw = firstHeader(req, PROJECT_HEADER);
            if (raw == null || raw.isBlank()) {
                reject(ctx, req, HttpResponseStatus.BAD_REQUEST, "2001",
                        "缺少 " + PROJECT_HEADER + " 头（project_id 隔离强制，01 §5.4）");
                return;
            }
            try {
                projectId = Long.valueOf(raw.trim());
            } catch (NumberFormatException e) {
                reject(ctx, req, HttpResponseStatus.BAD_REQUEST, "2001",
                        PROJECT_HEADER + " 头非数字");
                return;
            }
        }
        ctx.channel().attr(AuthContext.ATTR).set(
                AuthContext.session(token, identity, projectId));
        ctx.fireChannelRead(req);
    }

    private static boolean isWrite(FullHttpRequest req) {
        String method = req.method().name().toUpperCase(java.util.Locale.ROOT);
        return method.equals("POST") || method.equals("PUT") || method.equals("DELETE");
    }

    private static String firstHeader(FullHttpRequest req, CharSequence name) {
        return req.headers().get(name);
    }

    private void reject(ChannelHandlerContext ctx, FullHttpRequest req,
                        HttpResponseStatus status, String code, String message) {
        ObjectNode env = JSON.createObjectNode();
        env.put("code", code);
        env.put("message", message);
        ObjectNode data = JSON.createObjectNode();
        data.put("path", req.uri());
        env.set("data", data);
        FullHttpResponse resp = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, status,
                Unpooled.copiedBuffer(env.toString(), CharsetUtil.UTF_8));
        resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=UTF-8");
        resp.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, resp.content().readableBytes());
        if (HttpHeaderValues.KEEP_ALIVE.contentEquals(req.headers().get(HttpHeaderNames.CONNECTION))) {
            resp.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
        }
        ctx.writeAndFlush(resp);
        ReferenceCountUtil.release(req);
    }
}