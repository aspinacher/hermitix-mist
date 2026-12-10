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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 目录/标签端点 handler 测试（TASK-016）：AuthFilter+Dispatcher 真实管线 + H2。
 *
 * <p>覆盖：缺 X-Project-Id → 2001（隔离强制在过滤器层）；建目录 200 + 树返回；
 * 根同名 3004/409；标签建/列表/删。
 */
class CategoryTagHandlerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TxTemplate tx;
    private HttpRouter router;
    private JdbcDataSource ds;
    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private long sysAdminId;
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
        ds.setURL("jdbc:h2:mem:mist-cth-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        projectId = newProject("P-" + tag, sysAdminId);
        CategoryTagService service = new CategoryTagService(tx,
                new ProjectAuthz(tx), () -> (s, u, a, t, i, p, d) -> { });
        router = new HttpRouter();
        CategoryTagHandler.register(router, service);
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
            com.hermitix.domain.mapper.ProjectMapper pm = s.getMapper(com.hermitix.domain.mapper.ProjectMapper.class);
            com.hermitix.domain.model.Project p = new com.hermitix.domain.model.Project();
            p.setName(name);
            p.setStatus("ACTIVE");
            p.setGuestDownloadEnabled(0);
            p.setCreatedBy(adminUserId);
            pm.insert(p);
            return p.getId();
        });
    }

    private JsonNode call(String token, Long projectHeader, String method, String path,
                         String body) {
        AuthContext.SessionUserResolver resolver = tk -> tk.equals("sys")
                ? new AuthContext.SessionIdentity(sysAdminId, "u", "U", "SYS_ADMIN")
                : null;
        EmbeddedChannel ch = new EmbeddedChannel(new AuthFilter(router, resolver),
                new com.hermitix.net.NettyBootstrap.DispatcherHandler(router));
        FullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1,
                HttpMethod.valueOf(method), path);
        if (token != null) {
            req.headers().set(HttpHeaderNames.AUTHORIZATION, "Bearer " + token);
        }
        if (projectHeader != null) {
            req.headers().set(AuthFilter.PROJECT_HEADER, String.valueOf(projectHeader));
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

    @Test
    @DisplayName("缺 X-Project-Id → 1005? 不——2001（过滤器层隔离强制）")
    void missingProjectHeaderRejected() {
        JsonNode r = call("sys", null, "POST", "/api/v1/categories",
                body("name", "目录-" + tag));
        assertNotNull(r);
        assertEquals("2001", r.get("code").asText());
    }

    @Test
    @DisplayName("建目录 200 + 目录树 children 组装 + 根同名 3004/409")
    void createAndTree() {
        JsonNode created = call("sys", projectId, "POST", "/api/v1/categories",
                body("name", "美术"));
        assertEquals("0", created.get("code").asText());
        long rootId = created.get("data").get("id").asLong();

        JsonNode child = call("sys", projectId, "POST", "/api/v1/categories",
                body("name", "角色", "parent_id", rootId));
        assertEquals("0", child.get("code").asText());

        JsonNode dup = call("sys", projectId, "POST", "/api/v1/categories",
                body("name", "美术"));
        assertEquals("3004", dup.get("code").asText());

        JsonNode tree = call("sys", projectId, "GET", "/api/v1/categories", null);
        assertEquals("0", tree.get("code").asText());
        JsonNode roots = tree.get("data");
        assertEquals(1, roots.size());
        assertEquals("美术", roots.get(0).get("name").asText());
        assertEquals(1, roots.get(0).get("children").size());
        assertEquals("角色", roots.get(0).get("children").get(0).get("name").asText());
    }

    @Test
    @DisplayName("标签：建 200 / 列表 1 / 同名 3004 / 删 200 / 再删 4007")
    void tagCrud() {
        JsonNode created = call("sys", projectId, "POST", "/api/v1/tags",
                body("name", "Q版"));
        assertEquals("0", created.get("code").asText());
        long tagId = created.get("data").get("id").asLong();

        JsonNode dup = call("sys", projectId, "POST", "/api/v1/tags",
                body("name", "Q版"));
        assertEquals("3004", dup.get("code").asText());

        JsonNode list = call("sys", projectId, "GET", "/api/v1/tags", null);
        assertEquals(1, list.get("data").size());

        JsonNode del = call("sys", projectId, "DELETE", "/api/v1/tags/" + tagId, null);
        assertEquals("0", del.get("code").asText());

        JsonNode delAgain = call("sys", projectId, "DELETE", "/api/v1/tags/" + tagId, null);
        assertEquals("4007", delAgain.get("code").asText());
    }
}