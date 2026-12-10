package com.hermitix.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hermitix.domain.DomainDataSource;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.AssetMapper;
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
 * 上传链路负例补充测试（TASK-018 正反案例验证）：越界块序 / 块大小不符 /
 * 他人任务不可见 / 已过期任务拒传 / 名称撞 uk 拒（含回收站）。
 */
class UploadNegativeTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TxTemplate tx;
    private HttpRouter router;
    private JdbcDataSource ds;
    private InMemoryBlobStore store;
    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private long sysAdminId;
    private long otherUserId;
    private long projectId;
    private long categoryId;
    private String sha;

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
        ds.setURL("jdbc:h2:mem:mist-un-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        otherUserId = newUser("other_" + tag, "USER");
        projectId = newProject("UN-" + tag, sysAdminId);
        categoryId = newCategory(projectId, "根目录");
        store = new InMemoryBlobStore();
        com.hermitix.config.ConfigLoader config =
                com.hermitix.config.ConfigLoader.load(Path.of("src/test/resources/fixture-application.yml"));
        UploadService service = new UploadService(tx, new ProjectAuthz(tx), store, config,
                () -> (s, u, a, t, i, p, d) -> { });
        router = new HttpRouter();
        UploadHandler.register(router, service);
        sha = sha256Hex("payload".getBytes(StandardCharsets.UTF_8));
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
                         byte[] bodyBytes, AuthContext.SessionIdentity ident) {
        AuthContext.SessionUserResolver resolver = tk -> {
            if (tk.equals("sys")) {
                return new AuthContext.SessionIdentity(sysAdminId, "u", "U", "SYS_ADMIN");
            }
            if (tk.equals("other")) {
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
    @DisplayName("负例：越界块序 2001 / 块大小不符 2001 / 他人任务 4006；同名上传按 TASK-044 走新版本（非 3004）")
    void negativeFlows() {
        // 1) 建任务（sysAdmin）
        JsonNode init = call("sys", projectId, "POST", "/api/v1/uploads/prechecks",
                body("name", "负例甲", "category_id", categoryId,
                        "sha256", sha, "size", 7).getBytes(StandardCharsets.UTF_8), null);
        long taskId = init.get("data").get("task_id").asLong();

        // 2) 越界块序（总数 1，index=5）
        JsonNode oob = call("sys", projectId, "PUT",
                "/api/v1/uploads/" + taskId + "/chunks/5",
                "payloadX".getBytes(StandardCharsets.UTF_8), null);
        assertEquals("2001", oob.get("code").asText());

        // 3) 块大小不符（期望 7 字节，给 3）
        JsonNode bad = call("sys", projectId, "PUT",
                "/api/v1/uploads/" + taskId + "/chunks/0",
                "abc".getBytes(StandardCharsets.UTF_8), null);
        assertEquals("2001", bad.get("code").asText());

        // 4) 他人（other）访问 sysAdmin 的任务 → 4006
        JsonNode other = call("other", projectId, "GET",
                "/api/v1/uploads/" + taskId, null, null);
        assertEquals("4006", other.get("code").asText());

        // 5) 正确块 → 完成
        JsonNode ok = call("sys", projectId, "PUT",
                "/api/v1/uploads/" + taskId + "/chunks/0",
                "payload".getBytes(StandardCharsets.UTF_8), null);
        assertEquals("0", ok.get("code").asText());
        JsonNode done = call("sys", projectId, "POST",
                "/api/v1/uploads/" + taskId + "/complete", null, null);
        assertEquals("0", done.get("code").asText());

        // 6) TASK-044：同名再发起（换 hash 避开秒传分支）→ **不再拒绝**，返回重名信息（告知性）
        String sha2 = sha256Hex("payload2".getBytes(StandardCharsets.UTF_8));
        JsonNode dup = call("sys", projectId, "POST", "/api/v1/uploads/prechecks",
                body("name", "负例甲", "category_id", categoryId,
                        "sha256", sha2, "size", 8).getBytes(StandardCharsets.UTF_8), null);
        assertEquals("0", dup.get("code").asText(), "同目录同名应放行（走新版本语义，非 3004）");
        long dupTaskId = dup.get("data").get("task_id").asLong();
        assertTrue(dup.get("data").has("duplicate"), "应下发重名提醒数据（客户端按 P7 开关展示）");
        assertEquals(2, dup.get("data").get("duplicate").get("next_version_no").asInt(),
                "重名提醒应预告下一版本号 v2");
        long firstAssetId = done.get("data").get("asset_id").asLong();
        assertEquals(firstAssetId, dup.get("data").get("duplicate").get("asset_id").asLong(),
                "重名指向同一素材（不是新建素材）");

        // 6b) 走完分块 → complete：同名素材追加为 v2（asset_id 不变）
        call("sys", projectId, "PUT", "/api/v1/uploads/" + dupTaskId + "/chunks/0",
                "payload2".getBytes(StandardCharsets.UTF_8), null);
        JsonNode dupDone = call("sys", projectId, "POST",
                "/api/v1/uploads/" + dupTaskId + "/complete", null, null);
        assertEquals("0", dupDone.get("code").asText(), dupDone.toString());
        assertEquals(firstAssetId, dupDone.get("data").get("asset_id").asLong(),
                "同名上传落同一素材（不新建 asset）");
        assertEquals(2, dupDone.get("data").get("version_no").asInt(), "版本号递增到 2");
        assertTrue(dupDone.get("data").get("is_new_version").asBoolean(), "应标记为新版本语义");

        // 7) 反例：同名素材**已在回收站**时上传同名仍被拒（软删除不释放名称——S0-02）
        //    本测试类只注册 UploadHandler（无 AssetHandler 路由）→ 直接在 DB 层置回收站态
        tx.inTxVoid(s -> s.getMapper(AssetMapper.class).updateStatus(firstAssetId, "DELETED"));
        String sha3 = sha256Hex("payload3".getBytes(StandardCharsets.UTF_8));
        JsonNode inBin = call("sys", projectId, "POST", "/api/v1/uploads/prechecks",
                body("name", "负例甲", "category_id", categoryId,
                        "sha256", sha3, "size", 8).getBytes(StandardCharsets.UTF_8), null);
        assertEquals("3004", inBin.get("code").asText(),
                "回收站同名仍占用名称（不自动恢复、不成新版本）: " + inBin.toString());
    }
}