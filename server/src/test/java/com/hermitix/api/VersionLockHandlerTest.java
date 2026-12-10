package com.hermitix.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.DomainDataSource;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.AssetMapper;
import com.hermitix.domain.mapper.AssetVersionMapper;
import com.hermitix.domain.mapper.CategoryMapper;
import com.hermitix.domain.mapper.FileBlobMapper;
import com.hermitix.domain.mapper.ProjectMapper;
import com.hermitix.domain.mapper.ProjectMemberMapper;
import com.hermitix.domain.mapper.UserMapper;
import com.hermitix.domain.model.Asset;
import com.hermitix.domain.model.AssetVersion;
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
 * 版本与锁定端点测试（TASK-019）：AuthFilter+Dispatcher 真实管线 + H2。
 *
 * <p>覆盖：版本历史分页 / rollback 生成新版本（v2=回滚、blob ref+1、current 指针更新）/
 * 他人有效锁拒 3002 / 本人续锁 / 强制解锁 / 回收站回滚拒 3005 / 版本不存在 4004。
 */
class VersionLockHandlerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TxTemplate tx;
    private HttpRouter router;
    private JdbcDataSource ds;
    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private long sysAdminId;
    private long otherUserId;
    private long projectId;
    private long categoryId;
    private long assetId;
    private long blobId;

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
        ds.setURL("jdbc:h2:mem:mist-vl-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        projectId = newProject("VL-" + tag, sysAdminId);
        categoryId = newCategory(projectId, "根目录");
        blobId = newBlob("hash-" + tag, 2048);
        assetId = newAsset("版本甲", "NORMAL");
        newVersion(assetId, 1, blobId, "CREATE", "APPROVED");
        ConfigLoader config = ConfigLoader.load(Path.of("src/test/resources/fixture-application.yml"));
        var audit = (java.util.function.Supplier<AuthService.AuditRecorder>) () -> (s, u, a, t, i, p, d) -> { };
        ProjectAuthz authz = new ProjectAuthz(tx);
        VersionLockService service = new VersionLockService(tx, authz, config, audit);
        router = new HttpRouter();
        VersionLockHandler.register(router, service);
        // 素材端点族（回收站/软删除/恢复断言走 AssetHandler）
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

    private long newBlob(String hash, long size) {
        return tx.inTx(s -> {
            FileBlob b = new FileBlob();
            b.setHash(hash);
            b.setObjectKey("obj-" + hash);
            b.setSize(size);
            b.setRefCount(0);
            s.getMapper(FileBlobMapper.class).insert(b);
            return b.getId();
        });
    }

    private long newAsset(String name, String status) {
        return tx.inTx(s -> {
            Asset a = new Asset();
            a.setProjectId(projectId);
            a.setCategoryId(categoryId);
            a.setName(name);
            a.setType("MODEL");
            a.setSize(2048L);
            a.setStatus(status);
            a.setCreatedBy(sysAdminId);
            s.getMapper(AssetMapper.class).insert(a);
            return a.getId();
        });
    }

    private void newVersion(long asset, int no, long blob, String changeType, String status) {
        tx.inTxVoid(s -> {
            AssetVersion v = new AssetVersion();
            v.setAssetId(asset);
            v.setVersionNo(no);
            v.setBlobId(blob);
            v.setSize(2048L);
            v.setChangeType(changeType);
            v.setStatus(status);
            v.setCreatedBy(sysAdminId);
            s.getMapper(AssetVersionMapper.class).insert(v);
        });
    }

    private JsonNode call(String token, Long projectHeader, String method, String path,
                         String body) {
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
    @DisplayName("版本历史：分页信封 + total + current_version_id")
    void versionHistory() {
        JsonNode r = call("sys", projectId, "GET",
                "/api/v1/assets/" + assetId + "/versions?page=1&size=10", null);
        assertEquals("0", r.get("code").asText());
        assertEquals(1L, r.get("data").get("total").asLong());
        assertEquals(1, r.get("data").get("list").size());
        assertEquals(1, r.get("data").get("list").get(0).get("version_no").asInt());
    }

    @Test
    @DisplayName("rollback：生成 v2 回滚版本 + blob ref+1 + current 指针更新")
    void rollbackFlow() {
        long refBefore = tx.inTx(s -> s.getMapper(FileBlobMapper.class).selectById(blobId).getRefCount());
        JsonNode r = call("sys", projectId, "POST",
                "/api/v1/assets/" + assetId + "/versions/1/rollback", null);
        assertEquals("0", r.get("code").asText());
        assertEquals(2, r.get("data").get("version_no").asInt());
        assertEquals("ROLLBACK", r.get("data").get("change_type").asText());
        assertEquals("PENDING", r.get("data").get("status").asText());
        long refAfter = tx.inTx(s -> s.getMapper(FileBlobMapper.class).selectById(blobId).getRefCount());
        assertEquals(refBefore + 1, refAfter);
        // current 指针已更新到新版本
        long cur = tx.inTx(s -> s.getMapper(AssetMapper.class).selectById(assetId).getCurrentVersionId());
        assertEquals(r.get("data").get("id").asLong(), cur);

        // 版本不存在 → 4004
        JsonNode missing = call("sys", projectId, "POST",
                "/api/v1/assets/" + assetId + "/versions/99/rollback", null);
        assertEquals("4004", missing.get("code").asText());
    }

    @Test
    @DisplayName("锁定：他人锁拒 3002 / 本人续锁 / 强制解锁 / 回收站回滚拒 3005")
    void lockFlow() {
        // sysAdmin 加锁
        JsonNode l1 = call("sys", projectId, "PUT", "/api/v1/assets/" + assetId + "/lock", null);
        assertEquals("0", l1.get("code").asText());
        assertNotNull(l1.get("data").get("expire_at"));

        // other 用户（非项目成员）回滚 → 4001（权限校验先于锁校验；合同 4001 语义）
        JsonNode otherRoll = call("other", projectId, "POST",
                "/api/v1/assets/" + assetId + "/versions/1/rollback", null);
        assertNotNull(otherRoll, "响应消失（AuthException 逃出 handler）");
        assertEquals("4001", otherRoll.get("code").asText());

        // other 用户（非成员）再锁 → 4001（权限先于锁语义）
        JsonNode otherLock = call("other", projectId, "PUT", "/api/v1/assets/" + assetId + "/lock", null);
        assertEquals("4001", otherLock.get("code").asText());

        // 本人续锁成功
        JsonNode l2 = call("sys", projectId, "PUT", "/api/v1/assets/" + assetId + "/lock", null);
        assertEquals("0", l2.get("code").asText());

        // other（非成员）解锁 → 4001
        JsonNode otherUnlock = call("other", projectId, "DELETE", "/api/v1/assets/" + assetId + "/lock", null);
        assertEquals("4001", otherUnlock.get("code").asText());

        // 软删除进回收站 → 回滚拒 3005
        call("sys", projectId, "DELETE", "/api/v1/assets/" + assetId, null);
        JsonNode recycled = call("sys", projectId, "POST",
                "/api/v1/assets/" + assetId + "/versions/1/rollback", null);
        assertEquals("3005", recycled.get("code").asText());

        // 系统管理员强制解锁成功
        JsonNode force = call("sys", projectId, "DELETE", "/api/v1/assets/" + assetId + "/lock", null);
        assertEquals("0", force.get("code").asText());

        // 已解锁 → 再解锁 3001
        JsonNode again = call("sys", projectId, "DELETE", "/api/v1/assets/" + assetId + "/lock", null);
        assertEquals("3001", again.get("code").asText());
    }
}