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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 游戏接入端点 HTTP handler（TASK-024，M2 F2.7/M6 F6.9；20 §5.5）。
 *
 * <p>POST /api/v1/games / GET /api/v1/games /
 * POST /api/v1/games/{gameId}/api-keys / GET .../api-keys /
 * POST /api/v1/api-keys/{keyId}/rotate / DELETE /api/v1/api-keys/{keyId}。
 * 全族系统管理员（authRequired，无 api_key 通道）。
 */
public final class GameHandler {

    private static final Logger LOG = LoggerFactory.getLogger(GameHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final GameService service;

    public GameHandler(GameService service) {
        this.service = service;
    }

    public static void register(HttpRouter router, GameService service) {
        GameHandler h = new GameHandler(service);
        router.register(new HttpRouter.RouteMeta("/api/v1/games", "POST", true, false, false),
                (req, ctx) -> h.createGame(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/games", "GET", true, false, false),
                (req, ctx) -> h.listGames(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/games/{gameId}/api-keys", "POST", true, false, false),
                (req, ctx) -> h.issueKey(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/games/{gameId}/api-keys", "GET", true, false, false),
                (req, ctx) -> h.listKeys(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/api-keys/{keyId}/rotate", "POST", true, false, false),
                (req, ctx) -> h.rotateKey(req, ctx));
        router.register(new HttpRouter.RouteMeta("/api/v1/api-keys/{keyId}", "DELETE", true, false, false),
                (req, ctx) -> h.revokeKey(req, ctx));
    }

    public void createGame(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            JsonNode body = JSON.readTree(req.content().toString(io.netty.util.CharsetUtil.UTF_8));
            Map<String, Object> data = service.createGame(AuthContext.current(ctx),
                    body.path("game_code").asText(null), body.path("name").asText(null),
                    body.path("project_id").isNumber() ? body.get("project_id").asLong() : 0,
                    body.path("remark").asText(null));
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (GameService.GameException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("创建游戏未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    public void listGames(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            Map<String, Object> data = service.listGames(AuthContext.current(ctx));
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (GameService.GameException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("游戏列表未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    public void issueKey(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            Matcher m = Pattern.compile("^/api/v1/games/(\\d+)/api-keys$")
                    .matcher(path(req.uri()));
            if (!m.matches()) {
                throw new GameService.GameException(
                        GameService.ERR_GAME_NOT_FOUND, "路径不匹配");
            }
            long gameId = Long.parseLong(m.group(1));
            JsonNode body = JSON.readTree(req.content().toString(io.netty.util.CharsetUtil.UTF_8));
            LocalDateTime expireAt = null;
            if (body.hasNonNull("expire_at") && !body.get("expire_at").asText().isBlank()) {
                try {
                    expireAt = LocalDateTime.parse(body.get("expire_at").asText());
                } catch (DateTimeParseException e) {
                    throw new GameService.GameException(
                            GameService.ERR_BAD_REQUEST, "expire_at 须为 ISO-8601（如 2027-12-31T00:00:00）");
                }
            }
            Map<String, Object> data = service.issueKey(AuthContext.current(ctx), gameId,
                    body.path("remark").asText(null), expireAt);
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (GameService.GameException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("签发密钥未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    public void listKeys(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            Matcher m = Pattern.compile("^/api/v1/games/(\\d+)/api-keys$")
                    .matcher(path(req.uri()));
            if (!m.matches()) {
                throw new GameService.GameException(
                        GameService.ERR_GAME_NOT_FOUND, "路径不匹配");
            }
            Map<String, Object> data = service.listKeys(AuthContext.current(ctx),
                    Long.parseLong(m.group(1)));
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (GameService.GameException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("密钥列表未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    public void rotateKey(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            Matcher m = Pattern.compile("^/api/v1/api-keys/(\\d+)/rotate$")
                    .matcher(path(req.uri()));
            if (!m.matches()) {
                throw new GameService.GameException(
                        GameService.ERR_GAME_NOT_FOUND, "路径不匹配");
            }
            Map<String, Object> data = service.rotateKey(AuthContext.current(ctx),
                    Long.parseLong(m.group(1)));
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (GameService.GameException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("轮换密钥未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    public void revokeKey(FullHttpRequest req, ChannelHandlerContext ctx) {
        try {
            Matcher m = Pattern.compile("^/api/v1/api-keys/(\\d+)$")
                    .matcher(path(req.uri()));
            if (!m.matches()) {
                throw new GameService.GameException(
                        GameService.ERR_GAME_NOT_FOUND, "路径不匹配");
            }
            Map<String, Object> data = service.revokeKey(AuthContext.current(ctx),
                    Long.parseLong(m.group(1)));
            writeJson(ctx, HttpResponseStatus.OK, envelope("0", "ok", data));
        } catch (GameService.GameException ex) {
            writeJson(ctx, statusFor(ex.code()), envelope(ex.code(), ex.getMessage(), null));
        } catch (Exception ex) {
            LOG.error("吊销密钥未处理异常", ex);
            writeJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, envelope("500", "服务内部错误", null));
        }
    }

    private static String path(String uri) {
        int i = uri.indexOf(63);
        return i < 0 ? uri : uri.substring(0, i);
    }

    private static HttpResponseStatus statusFor(String code) {
        return switch (code) {
            case "2001" -> HttpResponseStatus.BAD_REQUEST;
            case "3001" -> HttpResponseStatus.CONFLICT;
            case "4005", "4007" -> HttpResponseStatus.NOT_FOUND;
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

    private static void writeJson(ChannelHandlerContext ctx, HttpResponseStatus status, Object body) {
        try {
            byte[] bytes = JSON.writeValueAsBytes(body);
            FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status,
                    Unpooled.copiedBuffer(bytes));
            resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=utf-8");
            resp.headers().set(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
            ctx.writeAndFlush(resp);
        } catch (Exception e) {
            LOG.error("游戏接入响应写回失败", e);
        }
    }
}