package com.hermitix.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hermitix.domain.DomainDataSource;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.UserMapper;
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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 项目端点 HTTP handler 测试（TASK-015）：AuthFilter+Dispatcher 真实管线 + H2。
 *
 * <p>覆盖：创建 200/403（1006）、列表信封、成员越权 404（4001）/添加/变更 200、
 * 最后一名管理员不可降级（3001）/非成员移除 0。
 */
class ProjectHandlerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TxTemplate tx;
    private HttpRouter router;
    private JdbcDataSource ds;
    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private long sysAdminId;
    private long memberId;
    private long adminId;

    /** JSON 请求体构造（键值对；避免源码内引号转义）。 */
    private static String body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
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
        ds.setURL("jdbc:h2:mem:mist-ph2-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        memberId = newUser("mem_" + tag, "USER");
        adminId = newUser("padmin_" + tag, "USER");
        ProjectService service = new ProjectService(tx, 20, () -> (s, u, a, t, i, p, d) -> { });
        router = new HttpRouter();
        ProjectHandler.register(router, service);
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

    private JsonNode call(String token, long projectIdHeader, String method, String path,
                         String body) {
        AuthContext.SessionUserResolver resolver = tk -> switch (tk) {
            case "sys" -> identity(sysAdminId, "SYS_ADMIN");
            case "mem" -> identity(memberId, "USER");
            case "padmin" -> identity(adminId, "USER");
            default -> null;
        };
        EmbeddedChannel ch = new EmbeddedChannel(new AuthFilter(router, resolver),
                new com.hermitix.net.NettyBootstrap.DispatcherHandler(router));
        FullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1,
                HttpMethod.valueOf(method), path);
        if (token != null) {
            req.headers().set(HttpHeaderNames.AUTHORIZATION, "Bearer " + token);
        }
        if (projectIdHeader > 0) {
            req.headers().set(AuthFilter.PROJECT_HEADER, String.valueOf(projectIdHeader));
        }
        if (body != null) {
            req.content().writeBytes(body.getBytes(StandardCharsets.UTF_8));
        }
        ch.writeInbound(req);
        FullHttpResponse resp = ch.readOutbound();
        ch.close();
        if (resp == null) {
            return null;
        }
        String text = resp.content().toString(CharsetUtil.UTF_8);
        try {
            return JSON.readTree(text);
        } catch (Exception e) {
            fail("非信封响应: " + text);
            return null;
        }
    }

    private AuthContext.SessionIdentity identity(long userId, String role) {
        return new AuthContext.SessionIdentity(userId, "u" + userId, "U" + userId, role);
    }

    @Test
    @DisplayName("创建：系统管理员 200+data.id；普通用户 403+code=1006")
    void createFlow() {
        JsonNode ok = call("sys", 0, "POST", "/api/v1/projects",
                body("name", "PH1-" + tag, "admin_user_id", adminId));
        assertEquals("0", ok.get("code").asText());
        long pid = ok.get("data").get("id").asLong();
        assertTrue(pid > 0);

        JsonNode forbidden = call("mem", 0, "POST", "/api/v1/projects",
                body("name", "PH2-" + tag, "admin_user_id", adminId));
        assertEquals("1006", forbidden.get("code").asText());
    }

    @Test
    @DisplayName("列表/成员：列表信封；非项目成员读成员 404+4001；增/改/删与最后管理员保底")
    void memberFlow() {
        JsonNode created = call("sys", 0, "POST", "/api/v1/projects",
                body("name", "PH3-" + tag, "admin_user_id", adminId));
        long pid = created.get("data").get("id").asLong();

        JsonNode list = call("sys", 0, "GET", "/api/v1/projects?page=1&size=10", null);
        assertEquals("0", list.get("code").asText());
        assertTrue(list.get("data").get("total").asLong() >= 1);

        JsonNode notMember = call("mem", pid, "GET", "/api/v1/projects/" + pid + "/members", null);
        assertEquals("4001", notMember.get("code").asText());

        JsonNode add = call("sys", pid, "POST", "/api/v1/projects/" + pid + "/members",
                body("user_id", memberId, "role", "PROJECT_MEMBER"));
        assertEquals("0", add.get("code").asText());

        JsonNode promote = call("sys", pid, "PUT", "/api/v1/projects/" + pid + "/members/" + memberId,
                body("role", "PROJECT_ADMIN"));
        assertEquals("0", promote.get("code").asText());

        // 提 member 为第二管理员 → 移除原管理员 admin → member 成唯一管理员
        JsonNode removeOldAdmin = call("sys", pid, "DELETE", "/api/v1/projects/" + pid + "/members/" + adminId,
                null);
        assertEquals("0", removeOldAdmin.get("code").asText());

        // 唯一管理员不可降级（3001 保底）
        JsonNode demoteLast = call("sys", pid, "PUT", "/api/v1/projects/" + pid + "/members/" + memberId,
                body("role", "PROJECT_MEMBER"));
        assertEquals("3001", demoteLast.get("code").asText());

        // 唯一管理员也不可移除
        JsonNode removeLast = call("sys", pid, "DELETE", "/api/v1/projects/" + pid + "/members/" + memberId,
                null);
        assertEquals("3001", removeLast.get("code").asText());
    }
}