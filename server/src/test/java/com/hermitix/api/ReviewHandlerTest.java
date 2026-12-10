package com.hermitix.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.DomainDataSource;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.CategoryMapper;
import com.hermitix.domain.mapper.FileBlobMapper;
import com.hermitix.domain.mapper.ProjectMapper;
import com.hermitix.domain.mapper.ProjectMemberMapper;
import com.hermitix.domain.mapper.UserMapper;
import com.hermitix.domain.model.Category;
import com.hermitix.domain.model.FileBlob;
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
 * 审核端点族测试（TASK-020，M3 F3.10）。
 *
 * <p>正例：项目管理员审核通过（版本迁移 APPROVED + 业务轨记录 + pending 队列清空）；
 * 反例：自审禁止 3006 / 无审核权 3006 / 重复审核 3006 / 退回缺意见 2001 /
 * 版本不存在 4004 / 非成员 4001 / 成员看 pending 3006。
 */
class ReviewHandlerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TxTemplate tx;
    private HttpRouter router;
    private JdbcDataSource ds;
    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private long sysAdminId;
    private long memberUserId;
    private long otherUserId;
    private long projectId;
    private long categoryId;
    private long blobId;
    private long assetId;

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
        ds.setURL("jdbc:h2:mem:mist-rv-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        memberUserId = newUser("mem_" + tag, "USER");
        otherUserId = newUser("out_" + tag, "USER");
        projectId = newProject("RV-" + tag, sysAdminId);
        addMember(projectId, memberUserId, "PROJECT_MEMBER");
        categoryId = newCategory(projectId, "根目录");
        blobId = newBlob("hash-" + tag, 2048);
        assetId = newAsset("审核素材", memberUserId, "PENDING");
        newVersion(assetId, 1, blobId, memberUserId, "PENDING");
        var audit = (java.util.function.Supplier<AuthService.AuditRecorder>) () -> (s, u, a, t, i, p, d) -> { };
        ProjectAuthz authz = new ProjectAuthz(tx);
        ReviewService service = new ReviewService(tx, authz, audit);
        router = new HttpRouter();
        ReviewHandler.register(router, service);
        ConfigLoader cfg = ConfigLoader.load(Path.of("src/test/resources/fixture-application.yml"));
        com.hermitix.api.VersionLockHandler.register(router,
                new VersionLockService(tx, authz, cfg, audit));
        com.hermitix.api.AssetHandler.register(router, new AssetService(tx, authz, audit));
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

    private void addMember(long projId, long userId, String role) {
        tx.inTxVoid(s -> {
            ProjectMember m = new ProjectMember();
            m.setProjectId(projId);
            m.setUserId(userId);
            m.setProjectRole(role);
            m.setCreatedBy(sysAdminId);
            s.getMapper(ProjectMemberMapper.class).insert(m);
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

    private long newBlob(String sha, long size) {
        return tx.inTx(s -> {
            FileBlob b = new FileBlob();
            b.setHash(sha);
            b.setSize(size);
            b.setRefCount(1);
            b.setObjectKey("k-" + sha);
            s.getMapper(FileBlobMapper.class).insert(b);
            return b.getId();
        });
    }

    private long newAsset(String name, long ownerId, String status) {
        return tx.inTx(s -> {
            com.hermitix.domain.model.Asset a = new com.hermitix.domain.model.Asset();
            a.setProjectId(projectId);
            a.setCategoryId(categoryId);
            a.setName(name);
            a.setType("MODEL");
            a.setSize(2048L);
            a.setStatus(status);
            a.setCreatedBy(ownerId);
            s.getMapper(com.hermitix.domain.mapper.AssetMapper.class).insert(a);
            return a.getId();
        });
    }

    private void newVersion(long asset, int no, long blob, long uploaderId, String status) {
        tx.inTxVoid(s -> {
            com.hermitix.domain.model.AssetVersion v = new com.hermitix.domain.model.AssetVersion();
            v.setAssetId(asset);
            v.setVersionNo(no);
            v.setBlobId(blob);
            v.setSize(2048L);
            v.setChangeType("CREATE");
            v.setStatus(status);
            v.setCreatedBy(uploaderId);
            s.getMapper(com.hermitix.domain.mapper.AssetVersionMapper.class).insert(v);
        });
    }

    private JsonNode call(String token, Long projectHeader, String method, String path,
                         String body) {
        AuthContext.SessionUserResolver resolver = tk -> {
            if (tk.equals("sys")) {
                return new AuthContext.SessionIdentity(sysAdminId, "u", "U", "SYS_ADMIN");
            }
            if (tk.equals("mem")) {
                return new AuthContext.SessionIdentity(memberUserId, "m", "M", "USER");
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
    @DisplayName("审核正例：管理员通过 v1 时版本转 APPROVED、业务轨留痕、pending 清空")
    void approveFlow() {
        JsonNode r = call("sys", projectId, "POST", "/api/v1/assets/" + assetId + "/review",
                body("version_no", 1, "result", "APPROVED", "comment", "合规"));
        assertEquals("0", r.get("code").asText());
        assertEquals("APPROVED", r.get("data").get("result").asText());
        JsonNode ver = call("sys", projectId, "GET", "/api/v1/assets/" + assetId + "/versions", null);
        assertEquals("APPROVED", ver.get("data").get("list").get(0).get("status").asText());
        JsonNode history = call("sys", projectId, "GET", "/api/v1/assets/" + assetId + "/reviews", null);
        assertEquals(1L, history.get("data").get("total").asLong());
        assertEquals("APPROVED", history.get("data").get("list").get(0).get("result").asText());
        assertEquals("合规", history.get("data").get("list").get(0).get("comment").asText());
        JsonNode pending = call("sys", null, "GET", "/api/v1/reviews/pending", null);
        assertEquals(0L, pending.get("data").get("total").asLong());
    }

    @Test
    @DisplayName("退回正例：REJECTED 需意见，无意见 2001，有意回显 version_status")
    void rejectFlow() {
        JsonNode bad = call("sys", projectId, "POST", "/api/v1/assets/" + assetId + "/review",
                body("version_no", 1, "result", "REJECTED"));
        assertEquals("2001", bad.get("code").asText());
        JsonNode r = call("sys", projectId, "POST", "/api/v1/assets/" + assetId + "/review",
                body("version_no", 1, "result", "REJECTED", "comment", "命名不合规"));
        assertEquals("0", r.get("code").asText());
        assertEquals("REJECTED", r.get("data").get("version_status").asText());
    }

    @Test
    @DisplayName("自审禁止：上传者即使升项目管理员再审本人版本仍 3006")
    void selfReviewRejected() {
        JsonNode r = call("mem", projectId, "POST", "/api/v1/assets/" + assetId + "/review",
                body("version_no", 1, "result", "APPROVED"));
        assertEquals("3006", r.get("code").asText());
        tx.inTxVoid(s -> s.getMapper(ProjectMemberMapper.class)
                .updateRole(projectId, memberUserId, "PROJECT_ADMIN"));
        JsonNode r2 = call("mem", projectId, "POST", "/api/v1/assets/" + assetId + "/review",
                body("version_no", 1, "result", "APPROVED"));
        assertEquals("3006", r2.get("code").asText());
    }

    @Test
    @DisplayName("无审核权：项目成员（非管理员）审核 → 4001（成员不在审核权角色内）")
    void memberCannotReview() {
        JsonNode r = call("mem", projectId, "POST", "/api/v1/assets/" + assetId + "/review",
                body("version_no", 1, "result", "APPROVED"));
        assertEquals("3006", r.get("code").asText());
    }

    @Test
    @DisplayName("重复审核：已审版本再审 → 3006，业务轨只一条")
    void duplicateReviewRejected() {
        call("sys", projectId, "POST", "/api/v1/assets/" + assetId + "/review",
                body("version_no", 1, "result", "APPROVED"));
        JsonNode again = call("sys", projectId, "POST", "/api/v1/assets/" + assetId + "/review",
                body("version_no", 1, "result", "REJECTED", "comment", "再试"));
        assertEquals("3006", again.get("code").asText());
        JsonNode history = call("sys", projectId, "GET", "/api/v1/assets/" + assetId + "/reviews", null);
        assertEquals(1L, history.get("data").get("total").asLong());
    }

    @Test
    @DisplayName("负例：版本不存在 4004 / 非成员 4001 / 成员看 pending 3006")
    void negatives() {
        JsonNode v404 = call("sys", projectId, "POST", "/api/v1/assets/" + assetId + "/review",
                body("version_no", 99, "result", "APPROVED"));
        assertEquals("4004", v404.get("code").asText());
        JsonNode out = call("out", projectId, "POST", "/api/v1/assets/" + assetId + "/review",
                body("version_no", 1, "result", "APPROVED"));
        assertEquals("4001", out.get("code").asText());
        JsonNode outH = call("out", projectId, "GET", "/api/v1/assets/" + assetId + "/reviews", null);
        assertEquals("4001", outH.get("code").asText());
        JsonNode memPending = call("mem", null, "GET", "/api/v1/reviews/pending", null);
        assertEquals("3006", memPending.get("code").asText());
    }

    @Test
    @DisplayName("pending 队列：系统管理员可见待审版本，审后清空")
    void pendingQueue() {
        JsonNode before = call("sys", null, "GET", "/api/v1/reviews/pending", null);
        assertEquals(1L, before.get("data").get("total").asLong());
        assertEquals("审核素材", before.get("data").get("list").get(0).get("asset_name").asText());
        assertEquals(1, before.get("data").get("list").get(0).get("version_no").asInt());
        call("sys", projectId, "POST", "/api/v1/assets/" + assetId + "/review",
                body("version_no", 1, "result", "APPROVED"));
        JsonNode after = call("sys", null, "GET", "/api/v1/reviews/pending", null);
        assertEquals(0L, after.get("data").get("total").asLong());
    }
}
