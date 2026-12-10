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

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回收站视图测试（TASK-037，M6 F6.1；端侧详设 §3.10 + 原型视图 I）。
 *
 * <p>覆盖：列表（项目级/全局双视图 + 删除人/删除时间/所属项目列表项字段）、恢复、
 * 彻底删除二次确认、恢复遇名称占用（M3 异常 11）、越权边界。
 */
class RecycleBinTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TxTemplate tx;
    private HttpRouter router;
    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private long sysAdminId;
    private long projectAdminId;
    private long memberId;
    private long projectId;
    private long categoryId;

    @BeforeEach
    void setUp() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mist-recycle-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        projectAdminId = newUser("padm_" + tag, "USER");
        memberId = newUser("mem_" + tag, "USER");
        projectId = newProject("回收-" + tag, sysAdminId);
        categoryId = newCategory(projectId, "回收目录");
        addMember(projectId, projectAdminId, "PROJECT_ADMIN");
        addMember(projectId, memberId, "PROJECT_MEMBER");

        AuthService.AuditRecorder audit = new AuditTrailWriter();
        ProjectAuthz authz = new ProjectAuthz(tx);
        AssetService assets = new AssetService(tx, authz, () -> audit);
        AdminService admin = new AdminService(tx, authz, null, () -> audit);
        AssetExportService exportService = new AssetExportService(tx, authz,
                ConfigLoader.load(Path.of("src/test/resources/fixture-auth-config.yml")), new com.hermitix.export.ExportQueue(), () -> audit);
        router = new HttpRouter();
        AssetHandler.register(router, assets);
        com.hermitix.export.ExportCleanupTask exportCleanup =
                new com.hermitix.export.ExportCleanupTask(tx,
                        ConfigLoader.load(Path.of("src/test/resources/fixture-auth-config.yml")));
        AdminHandler.register(router, admin, exportService, exportCleanup);
    }

    private long newUser(String username, String globalRole) {
        return tx.inTx(s -> {
            User u = new User();
            u.setUsername(username);
            u.setPasswordHash("x");
            u.setGlobalRole(globalRole);
            u.setStatus("ACTIVE");
            s.getMapper(UserMapper.class).insert(u);
            return u.getId();
        });
    }

    private long newProject(String name, long adminUserId) {
        return tx.inTx(s -> {
            Project p = new Project();
            p.setName(name);
            p.setStatus("ACTIVE");
            p.setGuestDownloadEnabled(0);
            p.setCreatedBy(adminUserId);
            s.getMapper(ProjectMapper.class).insert(p);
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
            Category c = new Category();
            c.setProjectId(projId);
            c.setParentId(null);
            c.setName(name);
            c.setCreatedBy(sysAdminId);
            s.getMapper(CategoryMapper.class).insert(c);
            return c.getId();
        });
    }

    private long newAsset(String name) {
        return tx.inTx(s -> {
            Asset a = new Asset();
            a.setProjectId(projectId);
            a.setCategoryId(categoryId);
            a.setName(name);
            a.setType("ART2D");
            a.setSize(10L);
            a.setStatus("NORMAL");
            a.setCreatedBy(sysAdminId);
            s.getMapper(AssetMapper.class).insert(a);
            // asset_version.blob_id NOT NULL——先造内容寻址 blob
            FileBlob blob = new FileBlob();
            blob.setHash(String.format("%064x", a.getId()));
            blob.setObjectKey(blob.getHash());
            blob.setSize(10L);
            blob.setRefCount(1);
            s.getMapper(FileBlobMapper.class).insert(blob);
            AssetVersion v = new AssetVersion();
            v.setAssetId(a.getId());
            v.setVersionNo(1);
            v.setBlobId(blob.getId());
            v.setSize(10L);
            v.setChangeType("UPLOAD");
            v.setStatus("NORMAL");
            v.setCreatedBy(sysAdminId);
            s.getMapper(AssetVersionMapper.class).insert(v);
            return a.getId();
        });
    }

    private JsonNode call(String token, String method, String path, String reqBody) {
        AuthContext.SessionUserResolver resolver = tk -> {
            if (tk.equals("sys")) {
                return new AuthContext.SessionIdentity(sysAdminId, "u", "U", "SYS_ADMIN");
            }
            if (tk.equals("padm")) {
                return new AuthContext.SessionIdentity(projectAdminId, "p", "P", "USER");
            }
            if (tk.equals("mem")) {
                return new AuthContext.SessionIdentity(memberId, "m", "M", "USER");
            }
            return null;
        };
        EmbeddedChannel ch = new EmbeddedChannel(new AuthFilter(router, resolver),
                new com.hermitix.net.NettyBootstrap.DispatcherHandler(router));
        FullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1,
                HttpMethod.valueOf(method), path);
        req.headers().set(HttpHeaderNames.AUTHORIZATION, "Bearer " + token);
        req.headers().set(AuthFilter.PROJECT_HEADER, String.valueOf(projectId));
        if (reqBody != null) {
            req.content().writeBytes(reqBody.getBytes(CharsetUtil.UTF_8));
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
    @DisplayName("正例：软删除写入删除人/删除时间，回收站列表可见（含所属项目/大类）")
    void recycleListShowsDeletedMetadata() {
        long aid = newAsset("待删甲");
        JsonNode del = call("sys", "DELETE", "/api/v1/assets/" + aid, null);
        assertEquals("0", del.get("code").asText(), del.toString());

        JsonNode list = call("sys", "GET", "/api/v1/admin/recycle?projectId=" + projectId, null);
        assertEquals("0", list.get("code").asText(), list.toString());
        assertEquals(1, list.get("data").get("total").asInt(), "回收站 1 条");
        JsonNode row = list.get("data").get("list").get(0);
        assertEquals("待删甲", row.get("name").asText());
        assertEquals("ART2D", row.get("type").asText(), "大类列");
        assertEquals(sysAdminId, row.get("deleted_by").asLong(), "删除人列");
        assertFalse(row.get("deleted_at").isNull(), "删除时间列");
        assertEquals(projectId, row.get("project_id").asLong(), "所属项目列");
    }

    @Test
    @DisplayName("正例：项目管理员项目级视图可见本项目回收站（scope=PROJECT）")
    void projectAdminViewsProjectScope() {
        long aid = newAsset("项目内甲");
        call("sys", "DELETE", "/api/v1/assets/" + aid, null);
        JsonNode list = call("padm", "GET", "/api/v1/admin/recycle?projectId=" + projectId, null);
        assertEquals("0", list.get("code").asText(), list.toString());
        assertEquals("PROJECT", list.get("data").get("scope").asText());
        assertEquals(1, list.get("data").get("total").asInt());
    }

    @Test
    @DisplayName("反例：普通成员查回收站被拒（1006）")
    void memberCannotListRecycle() {
        JsonNode resp = call("mem", "GET", "/api/v1/admin/recycle?projectId=" + projectId, null);
        assertEquals("1006", resp.get("code").asText(), resp.toString());
    }

    @Test
    @DisplayName("反例：项目管理员查全局回收站被拒（1006，须指定项目）")
    void projectAdminCannotViewGlobalScope() {
        JsonNode resp = call("padm", "GET", "/api/v1/admin/recycle", null);
        assertEquals("1006", resp.get("code").asText(), resp.toString());
    }

    @Test
    @DisplayName("正例：恢复后素材回到正常态且清空回收站元数据")
    void restoreClearsMetadata() {
        long aid = newAsset("恢复甲");
        call("sys", "DELETE", "/api/v1/assets/" + aid, null);
        JsonNode restore = call("sys", "POST", "/api/v1/assets/" + aid + "/restore", "{}");
        assertEquals("0", restore.get("code").asText(), restore.toString());

        var asset = tx.inTx(s -> s.getMapper(AssetMapper.class).selectById(aid));
        assertEquals("NORMAL", asset.getStatus(), "恢复后状态正常");
        assertNull(asset.getDeletedBy(), "恢复后清空删除人");
        assertNull(asset.getDeletedAt(), "恢复后清空删除时间");
    }

    @Test
    @DisplayName("正例：软删除不释放名称——同项目同目录同名新建被拒（G-B02/S0-02 口径）")
    void softDeleteKeepsNameOccupied() {
        long aid = newAsset("占用甲");
        call("sys", "DELETE", "/api/v1/assets/" + aid, null);
        // 素材经上传 complete 创建，无「直接创建」端点——故在 DB 层验证占用口径：
        // 同项目同目录同名插入必须撞 uk_asset（软删除不释放名称）。
        RuntimeException ex = assertThrows(RuntimeException.class, () ->
                tx.inTxVoid(s -> {
                    Asset a = new Asset();
                    a.setProjectId(projectId);
                    a.setCategoryId(categoryId);
                    a.setName("占用甲");
                    a.setType("ART2D");
                    a.setSize(1L);
                    a.setStatus("NORMAL");
                    a.setCreatedBy(sysAdminId);
                    s.getMapper(AssetMapper.class).insert(a);
                }));
        assertTrue(ex.getMessage().contains("UK_ASSET")
                        || ex.getMessage().contains("Unique")
                        || ex.getMessage().contains("unique"),
                "同名插入应撞唯一约束（软删除不释放名称）: " + ex.getMessage());
    }

    @Test
    @DisplayName("反例：彻底删除缺 confirm=true 被拒（2001，二次确认强制）")
    void purgeRequiresConfirm() {
        long aid = newAsset("彻底甲");
        call("sys", "DELETE", "/api/v1/assets/" + aid, null);
        JsonNode resp = call("sys", "DELETE",
                "/api/v1/admin/recycle/" + aid + "?projectId=" + projectId, null);
        assertEquals("2001", resp.get("code").asText(), resp.toString());
    }
}