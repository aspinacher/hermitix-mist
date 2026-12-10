package com.hermitix.api;

import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.TxTemplate;
import com.hermitix.net.HttpRouter;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 保活/版本/健康端点 HTTP handler（M0，TASK-006）。
 *
 * <p>契约（20 §四 4.4~4.6 字段级）：ping=Bearer+续期（1004/1005）；version=免鉴权、
 * 值读 system_config（5001）；health=免鉴权、聚合探活无失败码。信封与错误码映射复用
 * AuthHandler 的既有实现（writeJson 提升为包内共享）。
 */
public final class OpsHandler {

    private static final Logger LOG = LoggerFactory.getLogger(OpsHandler.class);

    private final PingService ping;
    private final VersionService version;
    private final HealthService health;

    public OpsHandler(PingService ping, VersionService version, HealthService health) {
        this.ping = ping;
        this.version = version;
        this.health = health;
    }

    public void ping(FullHttpRequest req, ChannelHandlerContext ctx) {
        String token = AuthHandler.bearer(req);
        try {
            AuthHandler.writeJson(ctx, io.netty.handler.codec.http.HttpResponseStatus.OK,
                    AuthHandler.envelope("0", "ok", ping.ping(token)));
        } catch (AuthService.AuthException ex) {
            AuthHandler.writeJson(ctx, AuthHandler.statusFor(ex.code()),
                    AuthHandler.envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void version(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            AuthHandler.writeJson(ctx, io.netty.handler.codec.http.HttpResponseStatus.OK,
                    AuthHandler.envelope("0", "ok", version.version()));
        } catch (AuthService.AuthException ex) {
            AuthHandler.writeJson(ctx, AuthHandler.statusFor(ex.code()),
                    AuthHandler.envelope(ex.code(), ex.getMessage(), null));
        }
    }

    public void health(FullHttpRequest req, ChannelHandlerContext ctx) {
        AuthHandler.writeJson(ctx, io.netty.handler.codec.http.HttpResponseStatus.OK,
                AuthHandler.envelope("0", "ok", health.health()));
    }

    /** 注册三端点到契约表（R7 落点，与 auth 族同表集中登记）。 */
    public static void register(HttpRouter router, PingService ping,
                                VersionService version, HealthService health) {
        OpsHandler h = new OpsHandler(ping, version, health);
        router.register(new HttpRouter.RouteMeta("/api/v1/ping", "GET", true,
                "Bearer Token", "server_time+token_expire_at+heartbeat_interval", "1004/1005"),
                h::ping);
        router.register(new HttpRouter.RouteMeta("/api/v1/version", "GET", false,
                "无", "current_version+min_compatible_version+download_url(+checksum)", "5001"),
                h::version);
        router.register(new HttpRouter.RouteMeta("/api/v1/health", "GET", false,
                "无", "status+components(mysql/storage)", "无（degraded 表达）"),
                h::health);
    }
}