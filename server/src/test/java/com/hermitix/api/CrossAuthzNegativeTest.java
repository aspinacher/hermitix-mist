package com.hermitix.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.DomainDataSource;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.CategoryMapper;
import com.hermitix.domain.mapper.ProjectMapper;
import com.hermitix.domain.mapper.ProjectMemberMapper;
import com.hermitix.domain.mapper.UserMapper;
import com.hermitix.domain.model.Category;
import com.hermitix.domain.model.Project;
import com.hermitix.domain.model.ProjectMember;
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
 * 横切鉴权负例测试（TASK-019 附带重构验证）：非项目成员调用业务端点必须落到信封，
 * 不允许「响应凭空消失」（ProjectAuthz.AuthException 必须被 handler 捕获）。
 *
 * <p>覆盖族：素材列表（4001）/ 目录树（4001）/ 上传发起（4001）。
 */
class CrossAuthzNegativeTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TxTemplate tx;
    private HttpRouter router;
    private JdbcDataSource ds;
    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private long sysAdminId;
    private long outsiderId;
    private long projectId;
    private long categoryId;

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
        ds.setURL("jdbc:h2:mem:mist-caz-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        outsiderId = newUser("out_" + tag, "USER");
        projectId = newProject("CA-" + tag, sysAdminId);
        categoryId = newCategory(projectId, "根目录");
        ConfigLoader config = ConfigLoader.load(Path.of("src/test/resources/fixture-application.yml"));
        ProjectAuthz authz = new ProjectAuthz(tx);
        var audit = (java.util.function.Supplier<AuthService.AuditRecorder>) () -> (s, u, a, t, i, p, d) -> { };
        router = new HttpRouter();
        com.hermitix.api.AssetHandler.register(router, new AssetService(tx, authz, audit));
        com.hermitix.api.CategoryTagHandler.register(router, new CategoryTagService(tx, authz, audit));
        com.hermitix.api.UploadHandler.register(router,
                new UploadService(tx, authz, new com.hermitix.storage.InMemoryBlobStore(), config, audit));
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
            ProjectMember m = new ProjectMember();
            m.setProjectId(p.getId());
            m.setUserId(adminUserId);
            m.setProjectRole("PROJECT_ADMIN");
            m.setCreatedBy(adminUserId);
            s.getMapper(ProjectMemberMapper.class).insert(m);
            return p.getId();
        });
    }

    private long newCategory(long projId, String name) {
        return tx.inTx(s -> {
            CategoryMapper cm = s.getMapper(CategoryMapper.class);
            Category c = new Category();
            c.setProjectId(projId);
            c.setName(name);
            c.setCreatedBy(sysAdminId);
            cm.insert(c);
            return c.getId();
        });
    }

    private JsonNode call(String token, Long projectHeader, String method, String path,
                         String body) {
        AuthContext.SessionUserResolver resolver = tk -> {
            if (tk.equals("sys")) {
                return new AuthContext.SessionIdentity(sysAdminId, "u", "U", "SYS_ADMIN");
            }
            if (tk.equals("out")) {
                return new AuthContext.SessionIdentity(outsiderId, "o", "O", "USER");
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
    @DisplayName("横切负例：非成员调用三族必须落 4001 信封（不允许响应消失）")
    void outsiderGetsEnvelope() {
        JsonNode assets = call("out", projectId, "GET", "/api/v1/assets", null);
        assertNotNull(assets, "素材列表响应消失（AuthException 逃出 handler）");
        assertEquals("4001", assets.get("code").asText());

        JsonNode tree = call("out", projectId, "GET", "/api/v1/categories", null);
        assertNotNull(tree, "目录树响应消失");
        assertEquals("4001", tree.get("code").asText());

        JsonNode up = call("out", projectId, "POST", "/api/v1/uploads/prechecks",
                body("name", "x", "category_id", categoryId,
                        "sha256", "a".repeat(64), "size", 1));
        assertNotNull(up, "上传发起响应消失");
        assertEquals("4001", up.get("code").asText());
    }
}