package com.hermitix.net;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;  
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Netty 装配（M0，TASK-004）。
 *
 * <p>职责（01 §11.3 类职责表）：HttpServerCodec/HttpObjectAggregator + keep-alive +
 * 心跳参数自配置（M6 F6.4）；请求经聚合后交 {@link HttpRouter} 分发，未命中 404。
 * 优雅停机：close(channel) + boss/worker 组 shutdownGracefully（kill 钩子在 MistServer 注册）。
 */
public final class NettyBootstrap {

    private static final Logger LOG = LoggerFactory.getLogger(NettyBootstrap.class);

    /** 聚合内容上限（M0：与 upload.max-file-size 同源外置前的保守固定值；分块上传不携全文）。 */
    private static final int MAX_CONTENT_LENGTH = 8 * 1024 * 1024;

    private final String host;
    private final int port;
    private final HttpRouter router;
    /** 鉴权过滤器（TASK-014；null=不启用，仅测试/退化场景）。 */
    private final AuthFilter authFilter;
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;

    public NettyBootstrap(String host, int port, HttpRouter router) {
        this(host, port, router, null);
    }

    /** 带鉴权过滤器的装配（TASK-014：codec → aggregator → authFilter → dispatcher）。 */
    public NettyBootstrap(String host, int port, HttpRouter router, AuthFilter authFilter) {
        this.host = host;
        this.port = port;
        this.router = router;
        this.authFilter = authFilter;
    }

    /** 装配并绑定端口（同步等待绑定结果）。 */
    public void start() {
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup();
        ServerBootstrap bootstrap = new ServerBootstrap();
        bootstrap.group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast(new HttpServerCodec());
                        ch.pipeline().addLast(new HttpObjectAggregator(MAX_CONTENT_LENGTH));
                        if (authFilter != null) {
                            ch.pipeline().addLast(authFilter);
                        }
                        ch.pipeline().addLast(new DispatcherHandler(router));
                    }
                });
        try {
            ChannelFuture future = bootstrap.bind(host, port).sync();
            serverChannel = future.channel();
            LOG.info("Netty 装配完成: {}:{}({} 条路由已注册)", host, port, router.size());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Netty 绑定被中断: " + host + ":" + port, e);
        }
    }

    /** 优雅停机：先关接入通道，再平滑关闭双线程组（0 静默期，M0 单机场景）。 */
    public void stop() {
        if (serverChannel != null) {
            serverChannel.close().awaitUninterruptibly();
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully();
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully();
        }
        LOG.info("Netty 优雅停机完成");
    }

    /** 分发器：聚合后的完整请求交路由；未命中由 HttpResponses 统一 404。 */
    /** 包内可见：供同包测试经 EmbeddedChannel 直测分发路径（不启真实端口）。 */
    public static final class DispatcherHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

        private final HttpRouter router;

        public DispatcherHandler(HttpRouter router) {
            this.router = router;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
            if (!router.dispatch(req, ctx)) {
                ctx.writeAndFlush(HttpResponses.notFound(req));
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            LOG.error("Netty 通道异常: {}", ctx.channel().remoteAddress(), cause);
            // TASK-059：原实现直接 close（客户端只得到连接重置，无任何可诊断信息）；
            // 现返回**标准错误信封**（5001 服务端内部错误）。
            FullHttpRequest req = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
            ctx.writeAndFlush(HttpResponses.error(
                    req, HttpResponseStatus.INTERNAL_SERVER_ERROR,
                    HttpResponses.ERR_INTERNAL, "服务端内部错误"));
        }
    }
}