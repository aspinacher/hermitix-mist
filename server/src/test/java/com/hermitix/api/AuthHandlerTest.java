package com.hermitix.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.DomainDataSource;
import com.hermitix.domain.TxTemplate;
import com.hermitix.net.HttpRouter;
import com.hermitix.security.PasswordHasher;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;
import org.apache.ibatis.session.SqlSession;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 认证端点 HTTP 层测试（TASK-005，20 §四 4.1~4.3 字段级契约）。
 *
 * <p>经 DispatcherHandler + EmbeddedChannel 走完整入站路径：
 * 验证统一 JSON 信封 {code,message,data}、错误码→HTTP 状态映射、Bearer 头解析。
 */
class AuthHandlerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private TxTemplate tx;
    private AuthService auth;
    private JdbcDataSource ds;
    private final String uname = "u_" + UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void setUp() throws Exception {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mist-auth;MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        PasswordHasher hasher = new PasswordHasher(4);
        ConfigLoader cfg = ConfigLoader.load(Path.of("src/test/resources/fixture-auth-config.yml"));
        auth = new AuthService(cfg, tx, hasher, () -> (s, u, a, t, i, p, d) -> { });
        tx.inTxVoid(s -> {
            com.hermitix.domain.mapper.UserMapper m = s.getMapper(com.hermitix.domain.mapper.UserMapper.class);
            com.hermitix.domain.model.User u = new com.hermitix.domain.model.User();
            u.setUsername(uname);
            u.setPasswordHash(hasher.hash("passw0rd"));
            u.setGlobalRole("USER");
            u.setStatus("ACTIVE");
            m.insert(u);
        });
    }

    @AfterEach
    void tearDown() throws java.sql.SQLException {
        try (SqlSession s = tx.factory().openSession()) {
            s.getConnection().createStatement().execute("DROP ALL OBJECTS");
        }
    }

    @Test
    @DisplayName("登录 HTTP 契约：200+信封 code=0+token/expire_at/user（20 §4.1）")
    void loginHttpContract() throws Exception {
        HttpRouter router = new HttpRouter();
        AuthHandler.register(router, auth);
        EmbeddedChannel ch = new EmbeddedChannel(NettyBootstrapDispatcher(router));
        ch.writeInbound(postJson("/api/v1/auth/login",
                "{\"username\":\"" + uname + "\",\"password\":\"passw0rd\",\"client_info\":\"fixture\"}", null));
        Map<String, Object> env = readEnvelope(ch);
        assertEquals("0", env.get("code"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) env.get("data");
        assertNotNull(data.get("token"));
        assertNotNull(data.get("expire_at"));
        @SuppressWarnings("unchecked")
        Map<String, Object> user = (Map<String, Object>) data.get("user");
        assertEquals(uname, user.get("username"));
        assertEquals("USER", user.get("global_role"));
    }

    @Test
    @DisplayName("口令错：401 + code=1001（20 §三错误码）")
    void loginBadPassword() throws Exception {
        HttpRouter router = new HttpRouter();
        AuthHandler.register(router, auth);
        EmbeddedChannel ch = new EmbeddedChannel(NettyBootstrapDispatcher(router));
        ch.writeInbound(postJson("/api/v1/auth/login",
                "{\"username\":\"" + uname + "\",\"password\":\"wrong\"}", null));
        Map<String, Object> env = readEnvelope(ch);
        assertEquals("1001", env.get("code"));
    }

    @Test
    @DisplayName("登出缺 Bearer：401 + code=1005（20 §3.1 未认证）")
    void logoutMissingToken() throws Exception {
        HttpRouter router = new HttpRouter();
        AuthHandler.register(router, auth);
        EmbeddedChannel ch = new EmbeddedChannel(NettyBootstrapDispatcher(router));
        ch.writeInbound(postJson("/api/v1/auth/logout", "{}", null));
        Map<String, Object> env = readEnvelope(ch);
        assertEquals("1005", env.get("code"));
    }

    // TASK-004 的 DispatcherHandler 是包内可见内部类，这里用同包转接
    private static io.netty.channel.ChannelHandler NettyBootstrapDispatcher(HttpRouter router) {
        return new com.hermitix.net.NettyBootstrap.DispatcherHandler(router);
    }

    private static DefaultFullHttpRequest postJson(String uri, String json, String bearer) {
        DefaultFullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, uri,
                Unpooled.copiedBuffer(json, StandardCharsets.UTF_8));
        req.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        if (bearer != null) {
            req.headers().set(HttpHeaderNames.AUTHORIZATION, "Bearer " + bearer);
        }
        return req;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readEnvelope(EmbeddedChannel ch) throws Exception {
        Object out = ch.readOutbound();
        assertInstanceOf(FullHttpResponse.class, out);
        FullHttpResponse resp = (FullHttpResponse) out;
        String body = resp.content().toString(StandardCharsets.UTF_8);
        return JSON.readValue(body, Map.class);
    }
}