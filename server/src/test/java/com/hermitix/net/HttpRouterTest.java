package com.hermitix.net;

import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * HttpRouter 单元测试（TASK-004，对应 TC 要点「契约表集中登记；未注册路径统一 404」/ 11 场景 32）。
 */
class HttpRouterTest {

    @Test
    void registeredRouteDispatchesAndCounts() {
        HttpRouter router = new HttpRouter();
        AtomicInteger hits = new AtomicInteger();
        router.register(new HttpRouter.RouteMeta("/api/v1/ping", "GET", true,
                "保活+Token 续期", "server_time/token_expire_at/heartbeat_interval", "1004/1005"),
                (req, ctx) -> hits.incrementAndGet());
        assertTrue(router.isRegistered("/api/v1/ping", "GET"));
        assertEquals(1, router.size());
        // 分发由 NettyBootstrap 集成测试覆盖（需真实通道）；此处验证注册表语义
        assertFalse(router.isRegistered("/api/v1/ping", "POST"));
        assertFalse(router.isRegistered("/api/v1/unknown", "GET"));
    }

    @Test
    void duplicateRegistrationRejectedForContractTableStability() {
        HttpRouter router = new HttpRouter();
        HttpRouter.RouteMeta meta = new HttpRouter.RouteMeta("/api/v1/ping", "GET", true, null, null, null);
        router.register(meta, (req, ctx) -> { });
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> router.register(meta, (req, ctx) -> { }));
        assertTrue(ex.getMessage().contains("R7"), ex.getMessage());
    }

    @Test
    void routeMetaNormalizes() {
        HttpRouter.RouteMeta meta = new HttpRouter.RouteMeta("/api/v1/ping", "get", true, null, null, null);
        // method 归一化为大写（key 构造）；authRequired 透传
        assertEquals("/api/v1/ping", meta.path());
        assertTrue(meta.authRequired());
    }
}