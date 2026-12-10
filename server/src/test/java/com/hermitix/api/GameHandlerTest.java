package com.hermitix.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.DomainDataSource;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.ApiKeyMapper;
import com.hermitix.domain.mapper.GameMapper;
import com.hermitix.domain.mapper.ProjectMapper;
import com.hermitix.domain.mapper.UserMapper;
import com.hermitix.domain.model.ApiKey;
import com.hermitix.domain.model.Game;
import com.hermitix.domain.model.Project;
import com.hermitix.domain.model.User;
import com.hermitix.net.AuthContext;
import com.hermitix.net.AuthFilter;
import com.hermitix.net.HttpRouter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;
import org.h2.jdbcx.JdbcDataSource;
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
 * 游戏接入端点族测试（TASK-024，M2 F2.7/M6 F6.9）。
 *
 * <p>正例：创建游戏/列表/签发（明文唯一返回）/列表不回显明文/轮换（旧吊销+新签）/吊销即时生效；
 * 反例：非系统管理员 1006 / game_code 占用 3001 / 项目重复绑定 3001 / 游戏不存在 4007 /
 * 已吊销再吊销 3001。
 */
class GameHandlerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TxTemplate tx;
    private HttpRouter router;
    private JdbcDataSource ds;
    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private long sysAdminId;
    private long otherUserId;
    private long projectId;

    private static String body(Object... kv) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        try {
            return JSON.writeValueAsString(m);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mist-gm-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        sysAdminId = newUser("sys_" + tag, "SYS_ADMIN");
        otherUserId = newUser("out_" + tag, "USER");
        projectId = newProject("GM-" + tag, sysAdminId);
        var audit = (java.util.function.Supplier<AuthService.AuditRecorder>) () -> (s, u, a, t, i, p, d) -> { };
        GameService service = new GameService(tx, audit);
        router = new HttpRouter();
        GameHandler.register(router, service);
    }

    private long newUser(String username, String globalRole) {
        return tx.inTx(s -> {
            UserMapper users = s.getMapper(UserMapper.class);
            User u = new User();
            u.setUsername(username);
            u.setPasswordHash("x");
            u.setGlobalRole(globalRole);
            u.setStatus("ACTIVE");
            users.insert(u);
            return u.getId();
        });
    }

    private long newProject(String name, long adminUserId) {
        return tx.inTx(s -> {
            ProjectMapper pm = s.getMapper(ProjectMapper.class);
            Project p = new Project();
            p.setName(name);
            p.setStatus("ACTIVE");
            p.setGuestDownloadEnabled(0);
            p.setCreatedBy(adminUserId);
            pm.insert(p);
            return p.getId();
        });
    }

    private JsonNode call(String token, String method, String path, String reqBody) {
        AuthContext.SessionUserResolver resolver = tk -> {
            if (tk.equals("sys")) {
                return new AuthContext.SessionIdentity(sysAdminId, "u", "U", "SYS_ADMIN");
            }
            if (tk.equals("out")) {
                return new AuthContext.SessionIdentity(otherUserId, "o", "O", "USER");
            }
            return null;
        };
        EmbeddedChannel ch = new EmbeddedChannel(new AuthFilter(router, resolver),
                new com.hermitix.net.NettyBootstrap.DispatcherHandler(router));
        FullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1,
                HttpMethod.valueOf(method), path);
        if (token != null) {
            req.headers().set(HttpHeaderNames.AUTHORIZATION, "Bearer " + token);
        }
        if (reqBody != null) {
            req.content().writeBytes(reqBody.getBytes(StandardCharsets.UTF_8));
        }
        ch.writeInbound(req);
        FullHttpResponse resp = ch.readOutbound();
        ch.close();
        assertNotNull(resp, "响应消失（handler 异常逃逸）");
        String text = resp.content().toString(CharsetUtil.UTF_8);
        try {
            return JSON.readTree(text);
        } catch (Exception e) {
            fail("非信封响应: " + text);
            return null;
        }
    }
    @Test
    @DisplayName("正例链：创建游戏→列表→签发（明文唯一）→列表不回显→轮换（旧吊销+新签）→吊销")
    void fullLifecycle() {
        JsonNode created = call("sys", "POST", "/api/v1/games",
                body("game_code", "GAME-" + tag, "name", "测试游戏", "project_id", projectId,
                        "remark", "接入方：QA"));
        assertEquals("0", created.get("code").asText());
        long gameId = created.get("data").get("id").asLong();
        assertEquals(projectId, created.get("data").get("project_id").asLong());

        JsonNode list = call("sys", "GET", "/api/v1/games", null);
        assertEquals(1, list.get("data").get("total").asInt());

        JsonNode issued = call("sys", "POST", "/api/v1/games/" + gameId + "/api-keys",
                body("remark", "gameserver-1"));
        assertEquals("0", issued.get("code").asText());
        String plain = issued.get("data").get("api_key").asText();
        assertTrue(plain.startsWith("hk_"), "明文形如 hk_<hex>");
        long keyId = issued.get("data").get("key_id").asLong();

        JsonNode keys = call("sys", "GET", "/api/v1/games/" + gameId + "/api-keys", null);
        assertEquals(1, keys.get("data").get("total").asInt());
        assertFalse(keys.get("data").get("list").get(0).has("api_key"), "列表不回显明文");
        assertEquals("ACTIVE", keys.get("data").get("list").get(0).get("status").asText());

        JsonNode rotated = call("sys", "POST", "/api/v1/api-keys/" + keyId + "/rotate", null);
        assertEquals("0", rotated.get("code").asText());
        String newPlain = rotated.get("data").get("api_key").asText();
        assertNotEquals(plain, newPlain);
        long newKeyId = rotated.get("data").get("key_id").asLong();
        assertNotEquals(keyId, newKeyId);

        JsonNode keysAfterRotate = call("sys", "GET", "/api/v1/games/" + gameId + "/api-keys", null);
        assertEquals(2, keysAfterRotate.get("data").get("total").asInt());
        boolean oldRevoked = false;
        for (var k : keysAfterRotate.get("data").get("list")) {
            if (k.get("key_id").asLong() == keyId) {
                oldRevoked = "REVOKED".equals(k.get("status").asText());
            }
        }
        assertTrue(oldRevoked, "旧密钥即时吊销");

        JsonNode revoked = call("sys", "DELETE", "/api/v1/api-keys/" + newKeyId, null);
        assertEquals("0", revoked.get("code").asText());
        assertEquals("REVOKED", revoked.get("data").get("status").asText());

        JsonNode revokeAgain = call("sys", "DELETE", "/api/v1/api-keys/" + newKeyId, null);
        assertEquals("3001", revokeAgain.get("code").asText());
    }

    @Test
    @DisplayName("负例：非系统管理员 1006 / game_code 占用 3001 / 项目重复绑定 3001 / 游戏不存在 4007")
    void negatives() {
        var out = call("out", "POST", "/api/v1/games",
                body("game_code", "X-" + tag, "name", "x", "project_id", projectId));
        assertEquals("1006", out.get("code").asText());

        call("sys", "POST", "/api/v1/games",
                body("game_code", "DUP-" + tag, "name", "游戏甲", "project_id", projectId));
        JsonNode dupCode = call("sys", "POST", "/api/v1/games",
                body("game_code", "DUP-" + tag, "name", "游戏乙", "project_id", projectId));
        assertEquals("3001", dupCode.get("code").asText());

        long pid2 = newProject("GM2-" + tag, sysAdminId);
        JsonNode dupProject = call("sys", "POST", "/api/v1/games",
                body("game_code", "OTHER-" + tag, "name", "游戏丙", "project_id", pid2));
        assertEquals("0", dupProject.get("code").asText());
        JsonNode dupAgain = call("sys", "POST", "/api/v1/games",
                body("game_code", "OTHER2-" + tag, "name", "游戏丁", "project_id", pid2));
        assertEquals("3001", dupAgain.get("code").asText());

        JsonNode ghost = call("sys", "POST", "/api/v1/games/99999999/api-keys", body("remark", "x"));
        assertEquals("4007", ghost.get("code").asText());
    }
}
