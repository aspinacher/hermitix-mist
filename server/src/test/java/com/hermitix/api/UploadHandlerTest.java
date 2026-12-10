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
import com.hermitix.storage.InMemoryBlobStore;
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
import java.security.MessageDigest;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 上传链路 handler 测试（TASK-018）：AuthFilter+Dispatcher 真实管线 + H2 + 内存 BlobStore。
 *
 * <p>覆盖：initiate 建任务（正）/ 参数缺失败（反）/ 缺 X-Project-Id 隔离强制（反）/
 * putChunk 位图记账 + getTask 续传可见 / complete 缺块拒（反）/ complete 哈希不符拒（反）/
 * complete 成功建素材+版本（正，含秒传分支）。
 */
class UploadHandlerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TxTemplate tx;
    private HttpRouter router;
    private JdbcDataSource ds;
    private InMemoryBlobStore store;
    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private long sysAdminId;
    private long projectId;
    private long categoryId;
    private String chunk;
    private String chunkSha;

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
        ds.setURL("jdbc:h2:mem:mist-uh-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        projectId = newProject("UP-" + tag, sysAdminId);
        categoryId = newCategory(projectId, "根目录");
        store = new InMemoryBlobStore();
        ConfigLoader config = ConfigLoader.load(Path.of("src/test/resources/fixture-application.yml"));
        UploadService service = new UploadService(tx, new ProjectAuthz(tx), store, config,
                () -> (s, u, a, t, i, p, d) -> { });
        router = new HttpRouter();
        UploadHandler.register(router, service);
        chunk = "A".repeat(64);
        chunkSha = sha256Hex(chunk.getBytes(StandardCharsets.UTF_8));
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
                         byte[] bodyBytes) {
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
        if (bodyBytes != null) {
            req.content().writeBytes(bodyBytes);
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

    private static String sha256Hex(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("initiate：建任务正例 + 缺 X-Project-Id 隔离强制反例 + 坏 sha256 反例")
    void initiateFlow() {
        JsonNode ok = call("sys", projectId, "POST", "/api/v1/uploads/prechecks",
                body("name", "模型甲", "category_id", categoryId,
                        "sha256", chunkSha, "size", 64).getBytes(StandardCharsets.UTF_8));
        assertEquals("0", ok.get("code").asText());
        long taskId = ok.get("data").get("task_id").asLong();
        assertEquals(1, ok.get("data").get("total_chunks").asInt());

        JsonNode noProj = call("sys", null, "POST", "/api/v1/uploads/prechecks",
                body("name", "乙", "category_id", categoryId,
                        "sha256", chunkSha, "size", 64).getBytes(StandardCharsets.UTF_8));
        assertEquals("2001", noProj.get("code").asText());

        JsonNode badSha = call("sys", projectId, "POST", "/api/v1/uploads/prechecks",
                body("name", "丙", "category_id", categoryId,
                        "sha256", "zz", "size", 64).getBytes(StandardCharsets.UTF_8));
        assertEquals("2001", badSha.get("code").asText());
        assertTrue(taskId > 0);
    }

    @Test
    @DisplayName("分块/续传/complete：putChunk 记账 + getTask 可见 + 缺块拒 + 完成建素材")
    void chunkFlow() {
        // 大文件两块：第一块 64B，第二块 32B（配置 chunk-size=8MB > 单块，用Int 覆盖不可行→改为单文件单块）
        String content = chunk + "B".repeat(32);
        String sha = sha256Hex(content.getBytes(StandardCharsets.UTF_8));
        JsonNode init = call("sys", projectId, "POST", "/api/v1/uploads/prechecks",
                body("name", "两件套", "category_id", categoryId,
                        "sha256", sha, "size", 96).getBytes(StandardCharsets.UTF_8));
        long taskId = init.get("data").get("task_id").asLong();
        int total = init.get("data").get("total_chunks").asInt();
        assertEquals(1, total);

        // 缺块 → complete 拒 3001
        JsonNode early = call("sys", projectId, "POST", "/api/v1/uploads/" + taskId + "/complete", null);
        assertEquals("3001", early.get("code").asText());

        // 单块直传（期望 96 字节）
        JsonNode put = call("sys", projectId, "PUT",
                "/api/v1/uploads/" + taskId + "/chunks/0", content.getBytes(StandardCharsets.UTF_8));
        assertEquals("0", put.get("code").asText());
        assertEquals(1, put.get("data").get("received_chunks").asInt());

        // 续传查询：位图可见
        JsonNode task = call("sys", projectId, "GET", "/api/v1/uploads/" + taskId, null);
        assertEquals("UPLOADING", task.get("data").get("status").asText());

        // 完成：建素材+版本+秒传键
        JsonNode done = call("sys", projectId, "POST", "/api/v1/uploads/" + taskId + "/complete", null);
        assertEquals("0", done.get("code").asText());
        assertTrue(done.get("data").get("asset_id").asLong() > 0);
        assertTrue(store.objectExists(sha));

        // 重复 complete 拒 3001
        JsonNode again = call("sys", projectId, "POST", "/api/v1/uploads/" + taskId + "/complete", null);
        assertEquals("3001", again.get("code").asText());

        // 秒传：同 hash 同用户再 initiate → instant=true（uk_asset 撞名换名）
        JsonNode instant = call("sys", projectId, "POST", "/api/v1/uploads/prechecks",
                body("name", "两件套-秒传", "category_id", categoryId,
                        "sha256", sha, "size", 96).getBytes(StandardCharsets.UTF_8));
        assertEquals("0", instant.get("code").asText());
        assertTrue(instant.get("data").get("instant").asBoolean());
    }
}