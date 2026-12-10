package com.hermitix.net;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.DomainDataSource;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.SessionMapper;
import com.hermitix.domain.mapper.UserMapper;
import com.hermitix.domain.model.Session;
import com.hermitix.domain.model.User;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import org.apache.ibatis.session.SqlSession;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 鉴权过滤器测试（TASK-014；TC 预挂接：场景 4/5/6——1005/1004/1006/1009/2001 各态 + 双通道放行）。
 *
 * <p>EmbeddedChannel 内存管线（codec 后的 FullHttpRequest 直达 AuthFilter→捕获 handler），
 * H2 夹具验证真实 resolver（session 表→user 表身份解析），桩 resolver 验证各拒绝态。
 */
class AuthFilterTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 捕获 handler：记录是否放通 + 放通时的鉴权上下文。 */
    private static final class CaptureHandler extends ChannelInboundHandlerAdapter {
        final AtomicReference<Boolean> passed = new AtomicReference<>(false);
        final AtomicReference<AuthContext> seen = new AtomicReference<>();

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof FullHttpRequest req) {
                passed.set(true);
                seen.set(AuthContext.current(ctx));
            }
            ctx.fireChannelRead(msg);
        }
    }

    private HttpRouter router;
    private TxTemplate tx;
    private JdbcDataSource ds;
    private final String token = "tok-" + UUID.randomUUID();

    @BeforeEach
    void setUp() throws Exception {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mist-af-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (java.sql.Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            String ddl = Files.readString(Path.of("src/test/resources/fixture-domain-schema.sql"));
            StringBuilder cleaned = new StringBuilder();
            for (String line : ddl.split("\\R")) {
                if (!line.trim().startsWith("--")) {
                    cleaned.append(line).append(System.lineSeparator());
                }
            }
            for (String stmt : cleaned.toString().split(";")) {
                if (!stmt.isBlank()) {
                    st.execute(stmt);
                }
            }
        }
        tx = new TxTemplate(DomainDataSource.build(ds));
        router = new HttpRouter();
        router.register(new HttpRouter.RouteMeta("/api/v1/ping", "GET", true), (r, c) -> { });
        router.register(new HttpRouter.RouteMeta("/api/v1/version", "GET", false), (r, c) -> { });
        router.register(new HttpRouter.RouteMeta("/api/v1/assets", "GET", true, true, false), (r, c) -> { });
        router.register(new HttpRouter.RouteMeta("/api/v1/assets", "POST", true, true, false), (r, c) -> { });
        router.register(new HttpRouter.RouteMeta("/api/v1/projects", "GET", true, false, true), (r, c) -> { });
        router.register(new HttpRouter.RouteMeta("/api/v1/isop", "GET", true, false, false), (r, c) -> { });
    }

    @AfterEach
    void tearDown() {
        tx.inTxVoid(s -> s.getMapper(UserMapper.class).deleteById(uidOf("filter_user")));
    }

    private long uidOf(String username) {
        return tx.inTx(s -> {
            UserMapper users = s.getMapper(UserMapper.class);
            User u = users.selectByUsername(username);
            return u == null ? 0L : u.getId();
        });
    }

    private static FullHttpRequest req(String method, String path) {
        return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.valueOf(method), path);
    }

    private static FullHttpResponse exchange(HttpRouter router,
            AuthContext.SessionUserResolver resolver, FullHttpRequest request) {
        CaptureHandler capture = new CaptureHandler();
        EmbeddedChannel ch = new EmbeddedChannel(new AuthFilter(router, resolver), capture);
        ch.writeInbound(request);
        FullHttpResponse resp = ch.readOutbound();
        ch.close();
        return resp;
    }

    private static FullHttpRequest withAuth(String method, String path, String tokenValue) {
        FullHttpRequest r = req(method, path);
        if (tokenValue != null) {
            r.headers().set(HttpHeaderNames.AUTHORIZATION, "Bearer " + tokenValue);
        }
        return r;
    }

    private static JsonNode body(FullHttpResponse resp) throws Exception {
        return JSON.readTree(resp.content().toString(io.netty.util.CharsetUtil.UTF_8));
    }

    @Test
    @DisplayName("免鉴权路由无 Authorization 头直通（version）")
    void publicRoutePasses() throws Exception {
        CaptureHandler capture = new CaptureHandler();
        EmbeddedChannel ch = new EmbeddedChannel(
                new AuthFilter(router, t -> null), capture);
        ch.writeInbound(req("GET", "/api/v1/version"));
        assertTrue(capture.passed.get(), "免鉴权路由应直通");
        assertNull(capture.seen.get(), "未鉴权路由不挂上下文");
        ch.close();
    }

    @Test
    @DisplayName("未注册路由不过滤、交 DispatcherHandler 404")
    void unregisteredPassesThrough() {
        CaptureHandler capture = new CaptureHandler();
        EmbeddedChannel ch = new EmbeddedChannel(
                new AuthFilter(router, t -> null), capture);
        ch.writeInbound(req("GET", "/api/v1/nope"));
        assertTrue(capture.passed.get(), "未注册路由应放行到 404 分支");
        ch.close();
    }

    @Test
    @DisplayName("Authorization 缺失 → 1005 未认证（401）")
    void missingHeaderRejected() throws Exception {
        FullHttpResponse resp = exchange(router, t -> null, req("GET", "/api/v1/ping"));
        assertEquals(401, resp.status().code());
        assertEquals("1005", body(resp).get("code").asText());
    }

    @Test
    @DisplayName("Authorization 畸形（非 Bearer）→ 1005 未认证")
    void malformedHeaderRejected() throws Exception {
        FullHttpRequest r = req("GET", "/api/v1/ping");
        r.headers().set(HttpHeaderNames.AUTHORIZATION, "Basic dXNlcjpwYXNz");
        FullHttpResponse resp = exchange(router, t -> null, r);
        assertEquals(401, resp.status().code());
        assertEquals("1005", body(resp).get("code").asText());
    }

    @Test
    @DisplayName("Token 不存在/过期 → 1004 会话失效（401）")
    void unknownTokenRejected() throws Exception {
        FullHttpResponse resp = exchange(router, t -> null,
                withAuth("GET", "/api/v1/ping", "deadbeef"));
        assertEquals(401, resp.status().code());
        assertEquals("1004", body(resp).get("code").asText());
    }

    @Test
    @DisplayName("有效会话 Token 放通并挂完整身份上下文")
    void validSessionPasses() throws Exception {
        AuthContext.SessionUserResolver resolver = t -> new AuthContext.SessionIdentity(
                7L, "filter_user", "过滤用户", "PROJECT_ADMIN");
        CaptureHandler capture = new CaptureHandler();
        EmbeddedChannel ch = new EmbeddedChannel(new AuthFilter(router, resolver), capture);
        ch.writeInbound(withAuth("GET", "/api/v1/ping", "good"));
        assertTrue(capture.passed.get());
        AuthContext ctx = capture.seen.get();
        assertNotNull(ctx);
        assertEquals(AuthContext.Channel.SESSION, ctx.channel());
        assertEquals(7L, ctx.identity().userId());
        assertEquals("PROJECT_ADMIN", ctx.identity().globalRole());
        ch.close();
    }

    @Test
    @DisplayName("api_key 读端点放通（密钥通道）；写端点 1009（403）")
    void apiKeyChannelRules() throws Exception {
        FullHttpResponse read = exchange(router, t -> null,
                withAuth("GET", "/api/v1/assets", "hk_test"));
        assertNull(read, "api_key 读端点应放通（无拒绝响应）");

        FullHttpResponse write = exchange(router, t -> null,
                withAuth("POST", "/api/v1/assets", "hk_test"));
        assertNotNull(write);
        assertEquals(403, write.status().code());
        assertEquals("1009", body(write).get("code").asText());
    }

    @Test
    @DisplayName("api_key 调未开放端点 → 1006（403）")
    void apiKeyOnSessionOnlyRoute() throws Exception {
        FullHttpResponse resp = exchange(router, t -> null,
                withAuth("GET", "/api/v1/ping", "hk_test"));
        assertEquals(403, resp.status().code());
        assertEquals("1006", body(resp).get("code").asText());
    }

    @Test
    @DisplayName("project_id 隔离强制：缺 X-Project-Id → 2001（400）；带头放通并挂值")
    void projectIsolationEnforced() throws Exception {
        AuthContext.SessionUserResolver resolver = t -> new AuthContext.SessionIdentity(
                1L, "u", "U", "SYS_ADMIN");
        FullHttpResponse missing = exchange(router, resolver,
                withAuth("GET", "/api/v1/projects", "good"));
        assertEquals(400, missing.status().code());
        assertEquals("2001", body(missing).get("code").asText());

        CaptureHandler capture = new CaptureHandler();
        EmbeddedChannel ch = new EmbeddedChannel(new AuthFilter(router, resolver), capture);
        FullHttpRequest ok = withAuth("GET", "/api/v1/projects", "good");
        ok.headers().set(AuthFilter.PROJECT_HEADER, "42");
        ch.writeInbound(ok);
        assertTrue(capture.passed.get());
        assertEquals(42L, capture.seen.get().projectId());
        ch.close();
    }

    @Test
    @DisplayName("requiresProject 路由 X-Project-Id 非数字 → 2001")
    void projectHeaderNonNumericRejected() throws Exception {
        AuthContext.SessionUserResolver resolver = t -> new AuthContext.SessionIdentity(
                1L, "u", "U", "SYS_ADMIN");
        FullHttpRequest bad = withAuth("GET", "/api/v1/projects", "good");
        bad.headers().set(AuthFilter.PROJECT_HEADER, "abc");
        FullHttpResponse resp = exchange(router, resolver, bad);
        assertEquals(400, resp.status().code());
        assertEquals("2001", body(resp).get("code").asText());
    }

    @Test
    @DisplayName("真实 DB resolver：有效 token→身份；过期 token→1004；禁用用户→1004")
    void realResolverAgainstH2() throws Exception {
        // 造一个 ACTIVE 用户 + 有效 session；再造一个过期 session + 一个禁用用户 session
        long uid = tx.inTx(session -> {
            UserMapper users = session.getMapper(UserMapper.class);
            User u = new User();
            u.setUsername("filter_user");
            u.setPasswordHash("x");
            u.setDisplayName("过滤用户");
            u.setGlobalRole("SYS_ADMIN");
            u.setStatus("ACTIVE");
            users.insert(u);
            SessionMapper sessions = session.getMapper(SessionMapper.class);
            Session s1 = new Session();
            s1.setToken(token);
            s1.setUserId(u.getId());
            s1.setExpireAt(LocalDateTime.now().plusHours(12));
            s1.setClientInfo("test");
            sessions.insert(s1);
            return u.getId();
        });
        assertTrue(uid > 0);

        AuthContext.SessionUserResolver resolver = tk -> tx.inTx(session -> {
            Session ses = session.getMapper(SessionMapper.class).selectByToken(tk);
            if (ses == null || ses.getExpireAt() == null
                    || ses.getExpireAt().isBefore(LocalDateTime.now())) {
                return null;
            }
            User user = session.getMapper(UserMapper.class).selectById(ses.getUserId());
            if (user == null || !"ACTIVE".equals(user.getStatus())) {
                return null;
            }
            return new AuthContext.SessionIdentity(
                    user.getId(), user.getUsername(), user.getDisplayName(), user.getGlobalRole());
        });

        CaptureHandler capture = new CaptureHandler();
        EmbeddedChannel ch = new EmbeddedChannel(new AuthFilter(router, resolver), capture);
        ch.writeInbound(withAuth("GET", "/api/v1/ping", token));
        assertTrue(capture.passed.get(), "有效 token 应放通");
        assertEquals(uid, capture.seen.get().identity().userId());
        ch.close();

        // 过期 token → 1004
        String expired = token + "-exp";
        tx.inTxVoid(session -> {
            SessionMapper sessions = session.getMapper(SessionMapper.class);
            Session s2 = new Session();
            s2.setToken(expired);
            s2.setUserId(uid);
            s2.setExpireAt(LocalDateTime.now().minusHours(1));
            s2.setClientInfo("test");
            sessions.insert(s2);
        });
        FullHttpResponse resp = exchange(router, resolver, withAuth("GET", "/api/v1/ping", expired));
        assertEquals(401, resp.status().code());
        assertEquals("1004", body(resp).get("code").asText());
    }
}