package com.hermitix.net;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;

/**
 * HTTP 响应写出助手（M0 骨架，TASK-004）。
 *
 * <p>统一响应头（content-type/keep-alive）与 404 兜底格式；
 * 业务信封（code/message/data）随 TASK-005/006 端点落地。
 */
public final class HttpResponses {

    private HttpResponses() {
    }

    /** 404 兜底：未注册路径统一 404（01 §11.3 HttpRouter 职责）。 */
    public static FullHttpResponse notFound(HttpRequest req) {
        // TASK-059：返回**标准错误信封**（20 §四 统一信封 {code,message,data}）——
        // 原实现返回纯文本 "404 Not Found: <uri>"，客户端无法解析出错误码（只能报「解析失败」）。
        return error(req, HttpResponseStatus.NOT_FOUND, ERR_ENDPOINT_NOT_FOUND, "端点不存在：" + req.uri());
    }

    /** 端点不存在/未注册（4xxx 资源定位类 → HTTP 404；20 §五 错误码体系 4008）。 */
    public static final String ERR_ENDPOINT_NOT_FOUND = "4008";

    /** 服务端内部错误（5xxx → HTTP 500；20 §五 错误码体系 5001）。 */
    public static final String ERR_INTERNAL = "5001";

    /**
     * 标准错误信封（统一 {code,message,data}；data 缺省为 null）。
     *
     * <p>TASK-059：所有服务端错误路径都应走本方法——纯文本响应会让客户端
     * `unwrap_data` 无法解析错误码，用户只看到「响应解析失败」。
     */
    public static FullHttpResponse error(
            HttpRequest req, HttpResponseStatus status, String code, String message) {
        String body = "{\"code\":\"" + code + "\",\"message\":\"" + jsonEscape(message) + "\",\"data\":null}";
        FullHttpResponse resp = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, status, Unpooled.copiedBuffer(body, CharsetUtil.UTF_8));
        resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=UTF-8");
        resp.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, resp.content().readableBytes());
        if (isKeepAlive(req)) {
            resp.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
        }
        return resp;
    }

    /** JSON 字符串最小转义（错误 message 可能含路径或用户输入）。 */
    private static String jsonEscape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    public static FullHttpResponse text(HttpRequest req, HttpResponseStatus status, String body) {
        FullHttpResponse resp = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, status, Unpooled.copiedBuffer(body, CharsetUtil.UTF_8));
        resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=UTF-8");
        resp.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, resp.content().readableBytes());
        if (isKeepAlive(req)) {
            resp.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
        }
        return resp;
    }

    public static boolean isKeepAlive(HttpRequest req) {
        return HttpHeaderValues.KEEP_ALIVE.contentEquals(req.headers().get(HttpHeaderNames.CONNECTION));
    }
}