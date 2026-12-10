package com.hermitix.net;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 路由分发集成测试（TASK-004）：经 DispatcherHandler 走完整入站路径，
 * 验证「命中分发 / 未注册统一 404」——不依赖真实端口（EmbeddedChannel 内存通道）。
 * 对应 11 场景 32（R7 契约表集中登记）TC 要点。
 */
class DispatcherHandlerTest {

    private FullHttpRequest get(String uri) {
        return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
    }

    @Test
    void registeredPathInvokesHandler() {
        HttpRouter router = new HttpRouter();
        AtomicInteger hits = new AtomicInteger();
        router.register(new HttpRouter.RouteMeta("/api/v1/ping", "GET", true, null, null, null),
                (req, ctx) -> hits.incrementAndGet());
        EmbeddedChannel ch = new EmbeddedChannel(new NettyBootstrap.DispatcherHandler(router));
        ch.writeInbound(get("/api/v1/ping"));
        assertEquals(1, hits.get(), "注册路径应命中 handler");
    }

    @Test
    void unregisteredPathReturns404() {
        HttpRouter router = new HttpRouter();
        router.register(new HttpRouter.RouteMeta("/api/v1/ping", "GET", true, null, null, null),
                (req, ctx) -> { });
        EmbeddedChannel ch = new EmbeddedChannel(new NettyBootstrap.DispatcherHandler(router));
        ch.writeInbound(get("/api/v1/unknown"));
        Object out = ch.readOutbound();
        assertInstanceOf(FullHttpResponse.class, out, "未注册路径应输出响应对象");
        FullHttpResponse resp = (FullHttpResponse) out;
        assertEquals(HttpResponseStatus.NOT_FOUND, resp.status(), "未注册路径统一 404");
    }

    @Test
    void methodMismatchReturns404() {
        HttpRouter router = new HttpRouter();
        router.register(new HttpRouter.RouteMeta("/api/v1/ping", "GET", true, null, null, null),
                (req, ctx) -> { });
        EmbeddedChannel ch = new EmbeddedChannel(new NettyBootstrap.DispatcherHandler(router));
        ch.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/v1/ping"));
        Object out = ch.readOutbound();
        assertInstanceOf(FullHttpResponse.class, out);
        assertEquals(HttpResponseStatus.NOT_FOUND, ((FullHttpResponse) out).status(),
                "契约表按 path+method 二元组：方法不匹配同样未命中");
    }

    @Test
    void not_found_returns_standard_error_envelope() {
        // TASK-059：未命中路由必须返回**标准错误信封**（20 §四 统一 {code,message,data}）——
        // 原实现返回纯文本，客户端无法解析错误码（只报「响应解析失败」）。
        HttpRouter router = new HttpRouter();
        EmbeddedChannel ch = new EmbeddedChannel(new NettyBootstrap.DispatcherHandler(router));
        ch.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET,
                "/api/v1/not-exist"));
        Object out = ch.readOutbound();
        assertInstanceOf(FullHttpResponse.class, out);
        FullHttpResponse resp = (FullHttpResponse) out;
        assertEquals(HttpResponseStatus.NOT_FOUND, resp.status(), "未命中路由统一 404");
        assertEquals("application/json; charset=UTF-8",
                resp.headers().get("content-type"), "错误响应必须是 JSON（否则客户端解析不出错误码）");
        String body = resp.content().toString(StandardCharsets.UTF_8);
        assertTrue(body.contains("\"code\":\"4008\""), "应携带端点不存在错误码 4008，实际: " + body);
        assertTrue(body.contains("\"data\":null"), "信封应含 data 字段，实际: " + body);
    }

    @Test
    void exception_in_handler_returns_5001_envelope() {
        // TASK-059：handler 抛异常时**不得直接断开连接**——应返回 5001 标准信封，
        // 否则客户端只得到连接重置，无任何可诊断信息。
        HttpRouter router = new HttpRouter();
        router.register(new HttpRouter.RouteMeta("/api/v1/boom", "GET", true),
                (req, ctx) -> { throw new IllegalStateException("boom"); });
        EmbeddedChannel ch = new EmbeddedChannel(new NettyBootstrap.DispatcherHandler(router));
        ch.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET,
                "/api/v1/boom"));
        Object out = ch.readOutbound();
        assertInstanceOf(FullHttpResponse.class, out, "异常路径应输出响应对象而非直接断开");
        FullHttpResponse resp = (FullHttpResponse) out;
        assertEquals(HttpResponseStatus.INTERNAL_SERVER_ERROR, resp.status(), "异常统一 500");
        String body = resp.content().toString(StandardCharsets.UTF_8);
        assertTrue(body.contains("\"code\":\"5001\""), "应携带服务端内部错误码 5001，实际: " + body);
    }
}
