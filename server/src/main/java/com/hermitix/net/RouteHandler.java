package com.hermitix.net;

import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.channel.ChannelHandlerContext;

/**
 * 路由处理器（M0 骨架，TASK-004）。
 *
 * <p>契约：handler 只处理业务语义；HTTP 编解码、响应写出由 net 层统一负责
 * （01 §11.3 类职责表）。M0 具体端点（auth/ping/version/health）在 TASK-005/006 挂接。
 */
@FunctionalInterface
public interface RouteHandler {

    /**
     * 处理一次匹配路由的请求。
     *
     * @param req  已聚合的完整请求（HttpObjectAggregator 保证）
     * @param ctx  通道上下文（响应经 {@link HttpResponses} 写出）
     */
    void handle(FullHttpRequest req, ChannelHandlerContext ctx);
}