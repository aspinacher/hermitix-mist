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
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 下载端点族测试（TASK-021，M3 F3.4）。
 *
 * <p>正例：当前版本 binary / 指定版本 content / 批量打包 zip；
 * 反例：待审遮蔽第三方 3006（上传者与项目管理员放行）/ 版本不存在 4004 /
 * 跨项目 4002 / 缺项目头 2001 / batch 空项 2001。
 */
class DownloadHandlerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TxTemplate tx;
    private HttpRouter router;
    private JdbcDataSource ds;
    private InMemoryBlobStore store;
    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private long sysAdminId;
    private long memberUserId;
    private long otherUserId;
    private long projectId;
    private long categoryId;
    private long approvedAsset;
    private long pendingAsset;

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
        ds.setURL("jdbc:h2:mem:mist-dl-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        projectId = newProject("DL-" + tag, sysAdminId);
        addMember(projectId, memberUserId, "PROJECT_MEMBER");
        addMember(projectId, otherUserId, "PROJECT_MEMBER");
        categoryId = newCategory(projectId, "根目录");
        store = new InMemoryBlobStore();
        long blobApprove = newBlob("hash-a-" + tag, "APPROVED-CONTENT".getBytes(StandardCharsets.UTF_8));
        long blobPending = newBlob("hash-p-" + tag, "PENDING-CONTENT".getBytes(StandardCharsets.UTF_8));
        approvedAsset = newAsset("已过素材", memberUserId, "NORMAL");
        newVersion(approvedAsset, 1, blobApprove, memberUserId, "APPROVED");
        tx.inTxVoid(s -> s.getMapper(com.hermitix.domain.mapper.AssetMapper.class)
                .updateCurrentVersion(approvedAsset, 16L,
                        s.getMapper(com.hermitix.domain.mapper.AssetVersionMapper.class)
                                .selectByAsset(approvedAsset).get(0).getId()));
        pendingAsset = newAsset("待审素材", otherUserId, "NORMAL");
        newVersion(pendingAsset, 1, blobPending, otherUserId, "PENDING");
        var audit = (java.util.function.Supplier<AuthService.AuditRecorder>) () -> (s, u, a, t, i, p, d) -> { };
        ProjectAuthz authz = new ProjectAuthz(tx);
        ConfigLoader cfg = ConfigLoader.load(Path.of("src/test/resources/fixture-application.yml"));
        DownloadService service = new DownloadService(tx, authz, store, cfg, audit);
        router = new HttpRouter();
        DownloadHandler.register(router, service);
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

    private long newBlob(String sha, byte[] data) {
        store.putObject(sha, data);
        return tx.inTx(s -> {
            FileBlob b = new FileBlob();
            b.setHash(sha);
            b.setObjectKey(sha);
            b.setSize((long) data.length);
            b.setRefCount(1);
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

    /** 原始字节响应（非 JSON 信封）；同时返回响应头。 */
    private io.netty.handler.codec.http.HttpResponse callRaw(String token,
                                                              Long projectHeader,
                                                              String method,
                                                              String path,
                                                              String reqBody) {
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
        if (reqBody != null) {
            req.content().writeBytes(reqBody.getBytes(StandardCharsets.UTF_8));
        }
        ch.writeInbound(req);
        FullHttpResponse resp = ch.readOutbound();
        ch.close();
        return resp;
    }

    private static byte[] payload(io.netty.handler.codec.http.HttpResponse resp) {
        return ((io.netty.buffer.ByteBufHolder) resp).content()
                .toString(CharsetUtil.UTF_8).getBytes(StandardCharsets.UTF_8);
    }

    private static JsonNode json(io.netty.handler.codec.http.HttpResponse resp) {
        String text = ((io.netty.buffer.ByteBufHolder) resp).content()
                .toString(CharsetUtil.UTF_8);
        try {
            return JSON.readTree(text);
        } catch (Exception e) {
            fail("非信封响应: " + text);
            return null;
        }
    }
    @Test
    @DisplayName("binary 正例：当前版本内容流 + 原名回传")
    void binaryOk() {
        var resp = callRaw("mem", projectId, "GET", "/api/v1/assets/" + approvedAsset + "/binary", null);
        assertEquals(200, resp.status().code());
        assertEquals("application/octet-stream",
                resp.headers().get(HttpHeaderNames.CONTENT_TYPE));
        assertEquals("已过素材", resp.headers().get("X-Asset-Name"));
        assertArrayEquals("APPROVED-CONTENT".getBytes(StandardCharsets.UTF_8), payload(resp));
    }

    @Test
    @DisplayName("content 正例：指定版本流；版本不存在 4004")
    void contentOk() {
        var resp = callRaw("mem", projectId, "GET",
                "/api/v1/assets/" + approvedAsset + "/versions/1/content", null);
        assertEquals(200, resp.status().code());
        assertArrayEquals("APPROVED-CONTENT".getBytes(StandardCharsets.UTF_8), payload(resp));
        var miss = callRaw("mem", projectId, "GET",
                "/api/v1/assets/" + approvedAsset + "/versions/9/content", null);
        assertEquals("4004", json(miss).get("code").asText());
    }

    @Test
    @DisplayName("待审遮蔽按版本粒度：第三方 3006；上传者与项目管理员放行")
    void pendingMask() {
        var third = callRaw("mem", projectId, "GET",
                "/api/v1/assets/" + pendingAsset + "/versions/1/content", null);
        assertEquals("3006", json(third).get("code").asText());
        var uploader = callRaw("out", projectId, "GET",
                "/api/v1/assets/" + pendingAsset + "/versions/1/content", null);
        assertEquals(200, uploader.status().code());
        var admin = callRaw("sys", projectId, "GET",
                "/api/v1/assets/" + pendingAsset + "/versions/1/content", null);
        assertEquals(200, admin.status().code());
    }

    @Test
    @DisplayName("负例：跨项目 4002 / 缺项目头 2001 / 素材不存在 4002")
    void negatives() {
        var cross = callRaw("sys", 999999L, "GET",
                "/api/v1/assets/" + approvedAsset + "/binary", null);
        assertEquals("4002", json(cross).get("code").asText());
        var noHeader = callRaw("mem", null, "GET",
                "/api/v1/assets/" + approvedAsset + "/binary", null);
        assertEquals("2001", json(noHeader).get("code").asText());
        var ghost = callRaw("mem", projectId, "GET",
                "/api/v1/assets/99999999/binary", null);
        assertEquals("4002", json(ghost).get("code").asText());
    }

    @Test
    @DisplayName("batch：第三方待审项整体 3006；管理员打包 zip（PK 头）；空项/缺字段 2001；幽灵素材 4002")
    void batchFlow() {
        String reqBody = "{\"items\":[{\"asset_id\":" + approvedAsset + ",\"version_no\":1},"
                + "{\"asset_id\":" + pendingAsset + ",\"version_no\":1}]}";
        var denied = callRaw("mem", projectId, "POST", "/api/v1/downloads/batch", reqBody);
        assertEquals("3006", json(denied).get("code").asText());
        var ok = callRaw("sys", projectId, "POST", "/api/v1/downloads/batch", reqBody);
        assertEquals(200, ok.status().code());
        byte[] zip = payload(ok);
        assertTrue(zip.length > 4 && zip[0] == 0x50 && zip[1] == 0x4B,
                "响应应为 zip（PK 魔数头）");
        var empty = callRaw("sys", projectId, "POST", "/api/v1/downloads/batch",
                "{\"items\":[]}");
        assertEquals("2001", json(empty).get("code").asText());
        var noItems = callRaw("sys", projectId, "POST", "/api/v1/downloads/batch", "{}");
        assertEquals("2001", json(noItems).get("code").asText());
        var ghost = callRaw("sys", projectId, "POST", "/api/v1/downloads/batch",
                "{\"items\":[{\"asset_id\":99999999,\"version_no\":1}]}");
        assertEquals("4002", json(ghost).get("code").asText());
    }
}
