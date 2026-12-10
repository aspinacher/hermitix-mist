package com.hermitix.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hermitix.domain.DomainDataSource;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.AssetVersionMapper;
import com.hermitix.domain.mapper.CategoryMapper;
import com.hermitix.domain.mapper.ProjectMapper;
import com.hermitix.domain.mapper.ProjectMemberMapper;
import com.hermitix.domain.mapper.UserMapper;
import com.hermitix.domain.model.Asset;
import com.hermitix.domain.model.AssetLock;
import com.hermitix.domain.model.AssetVersion;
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
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 素材端点 handler 测试（TASK-017）：AuthFilter+Dispatcher 真实管线 + H2。
 *
 * <p>覆盖：建素材直插（绕过上传链路）→ 列表分页/筛选 → 详情含当前版本 →
 * 编辑改名 uk 冲突 3004/409 → 软删除 200 → 锁定素材删 3002 → 恢复 200。
 */
class AssetHandlerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TxTemplate tx;
    private HttpRouter router;
    private JdbcDataSource ds;
    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private long sysAdminId;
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
        ds.setURL("jdbc:h2:mem:mist-ah-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        projectId = newProject("AP-" + tag, sysAdminId);
        categoryId = newCategory(projectId, "根目录");
        AssetService service = new AssetService(tx, new ProjectAuthz(tx), () -> (s, u, a, t, i, p, d) -> { });
        router = new HttpRouter();
        AssetHandler.register(router, service);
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

    private long newAsset(String name, String status) {
        return tx.inTx(s -> {
            com.hermitix.domain.mapper.AssetMapper am =
                    s.getMapper(com.hermitix.domain.mapper.AssetMapper.class);
            Asset a = new Asset();
            a.setProjectId(projectId);
            a.setCategoryId(categoryId);
            a.setName(name);
            a.setType("MODEL");
            a.setSize(1024L);
            a.setStatus(status == null ? "NORMAL" : status);
            a.setCreatedBy(sysAdminId);
            am.insert(a);
            return a.getId();
        });
    }

    private void addVersion(long assetId, int no) {
        tx.inTxVoid(s -> {
            AssetVersion v = new AssetVersion();
            v.setAssetId(assetId);
            v.setVersionNo(no);
            v.setBlobId(1L);
            v.setSize(1024L);
            v.setChangeType("CREATE");
            v.setStatus("APPROVED");
            v.setCreatedBy(sysAdminId);
            s.getMapper(AssetVersionMapper.class).insert(v);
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
    @DisplayName("列表/详情：分页信封+kw 筛选；详情含 current_version")
    void listAndDetail() {
        long a1 = newAsset("模型甲", null);
        addVersion(a1, 1);
        tx.inTxVoid(s -> s.getMapper(com.hermitix.domain.mapper.AssetMapper.class)
                .updateCurrentVersion(a1, 1024L, 1L));
        newAsset("贴图乙", null);

        JsonNode list = call("sys", projectId, "GET", "/api/v1/assets?page=1&size=10", null);
        assertEquals("0", list.get("code").asText());
        assertEquals(2L, list.get("data").get("total").asLong());
        assertEquals(2, list.get("data").get("list").size());

        JsonNode kw = call("sys", projectId, "GET", "/api/v1/assets?kw=模型", null);
        assertEquals(1L, kw.get("data").get("total").asLong());

        JsonNode detail = call("sys", projectId, "GET", "/api/v1/assets/" + a1, null);
        assertEquals("0", detail.get("code").asText());
        assertNotNull(detail.get("data").get("current_version"));
        assertEquals(1, detail.get("data").get("current_version").get("version_no").asInt());
    }

    @Test
    @DisplayName("编辑：改名同目录撞 uk → 3004；换名成功 200")
    void updateFlow() {
        long a1 = newAsset("模型甲", null);
        newAsset("模型乙", null);

        JsonNode dup = call("sys", projectId, "PUT", "/api/v1/assets/" + a1,
                body("name", "模型乙", "category_id", categoryId));
        assertEquals("3004", dup.get("code").asText());

        JsonNode ok = call("sys", projectId, "PUT", "/api/v1/assets/" + a1,
                body("name", "模型丙", "category_id", categoryId, "description", "改过了"));
        assertEquals("0", ok.get("code").asText());
        assertEquals("模型丙", ok.get("data").get("name").asText());
    }

    @Test
    @DisplayName("软删除/恢复/锁定：删除 200→列表默认不含→锁定删 3002→恢复 200")
    void deleteRestoreLockFlow() {
        long a1 = newAsset("模型甲", null);

        // 他人锁定素材 → 删除拒 3002（锁只挡他人；持锁人本人可删，TASK-019 锁语义对齐）
        long otherUserId = tx.inTx(s -> {
            com.hermitix.domain.model.User u = new com.hermitix.domain.model.User();
            u.setUsername("other_" + tag);
            u.setPasswordHash("x");
            u.setGlobalRole("USER");
            u.setStatus("ACTIVE");
            s.getMapper(com.hermitix.domain.mapper.UserMapper.class).insert(u);
            return u.getId();
        });
        tx.inTxVoid(s -> {
            AssetLock lock = new AssetLock();
            lock.setAssetId(a1);
            lock.setLockedBy(otherUserId);
            lock.setExpireAt(LocalDateTime.now().plusHours(2));
            s.getMapper(com.hermitix.domain.mapper.AssetLockMapper.class).insert(lock);
        });
        JsonNode locked = call("sys", projectId, "DELETE", "/api/v1/assets/" + a1, null);
        assertEquals("3002", locked.get("code").asText());

        // 解锁（物理删锁行）→ 删除 200 → 默认列表不含回收站
        tx.inTxVoid(s -> s.getMapper(com.hermitix.domain.mapper.AssetLockMapper.class)
                .deleteByAsset(a1));
        JsonNode del = call("sys", projectId, "DELETE", "/api/v1/assets/" + a1, null);
        assertEquals("0", del.get("code").asText());

        JsonNode listAfter = call("sys", projectId, "GET", "/api/v1/assets", null);
        assertEquals(0L, listAfter.get("data").get("total").asLong());

        // 回收站筛选可见 + 恢复 200
        JsonNode recycled = call("sys", projectId, "GET", "/api/v1/assets?status=DELETED", null);
        assertEquals(1L, recycled.get("data").get("total").asLong());

        JsonNode restore = call("sys", projectId, "POST", "/api/v1/assets/" + a1 + "/restore", null);
        assertEquals("0", restore.get("code").asText());

        JsonNode listFinal = call("sys", projectId, "GET", "/api/v1/assets", null);
        assertEquals(1L, listFinal.get("data").get("total").asLong());
    }
}