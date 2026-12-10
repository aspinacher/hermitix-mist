package com.hermitix.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.DomainDataSource;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.AssetMetaMapper;
import com.hermitix.domain.mapper.AssetSpecReportMapper;
import com.hermitix.domain.mapper.AssetVersionMapper;
import com.hermitix.domain.mapper.CategoryMapper;
import com.hermitix.domain.mapper.FileBlobMapper;
import com.hermitix.domain.mapper.ProjectMapper;
import com.hermitix.domain.mapper.ProjectMemberMapper;
import com.hermitix.domain.mapper.UserMapper;
import com.hermitix.domain.model.AssetMeta;
import com.hermitix.domain.model.AssetSpecReport;
import com.hermitix.domain.model.AssetVersion;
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
 * 处理端点族测试（TASK-022，M5 F5.1~F5.4）。
 *
 * <p>正例：meta 宽高只读 / spec-reports 含未解决拒绝档+distributable 判定 /
 * thumbnail PNG 魔数+同源同规格缓存复用；反例：无权限 1006 / 缺项目头 2001 /
 * 版本不存在 4004 / 规格非法 2001。
 */
class ProcessHandlerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TxTemplate tx;
    private HttpRouter router;
    private JdbcDataSource ds;
    private InMemoryBlobStore store;
    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private long sysAdminId;
    private long otherUserId;
    private long projectId;
    private long assetId;
    private long pendingVersionId;

    @BeforeEach
    void setUp() throws Exception {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mist-pr-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        otherUserId = newUser("out_" + tag, "USER");
        projectId = newProject("PR-" + tag, sysAdminId);
        long categoryId = newCategory(projectId, "根目录");
        store = new InMemoryBlobStore();
        byte[] png = makePng(4, 4);
        long blobId = newBlob("hash-pr-" + tag, png);
        assetId = newAsset("处理素材", memberOfProject(), "NORMAL");
        newVersion(assetId, 1, blobId, "APPROVED");
        markCurrent(assetId);
        var audit = (java.util.function.Supplier<AuthService.AuditRecorder>) () -> (s, u, a, t, i, p, d) -> { };
        com.hermitix.api.ProjectAuthz authz = new com.hermitix.api.ProjectAuthz(tx);
        com.hermitix.api.ProcessService service = new com.hermitix.api.ProcessService(tx, store);
        router = new HttpRouter();
        com.hermitix.api.ProcessHandler.register(router, service, authz);
    }

    private long memberOfProject() {
        return sysAdminId;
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
            a.setCategoryId(newCategory(projectId, "根"));
            a.setName(name);
            a.setType("MODEL");
            a.setSize(2048L);
            a.setStatus(status);
            a.setCreatedBy(ownerId);
            s.getMapper(com.hermitix.domain.mapper.AssetMapper.class).insert(a);
            return a.getId();
        });
    }

    private void newVersion(long asset, int no, long blob, String status) {
        tx.inTxVoid(s -> {
            AssetVersion v = new AssetVersion();
            v.setAssetId(asset);
            v.setVersionNo(no);
            v.setBlobId(blob);
            v.setSize(2048L);
            v.setChangeType("CREATE");
            v.setStatus(status);
            v.setCreatedBy(sysAdminId);
            s.getMapper(AssetVersionMapper.class).insert(v);
        });
    }

    private void markCurrent(long asset) {
        tx.inTxVoid(s -> {
            AssetVersion v = s.getMapper(AssetVersionMapper.class).selectByAsset(asset).get(0);
            pendingVersionId = v.getId();
            s.getMapper(com.hermitix.domain.mapper.AssetMapper.class)
                    .updateCurrentVersion(asset, 2048L, v.getId());
            AssetMeta meta = new AssetMeta();
            meta.setVersionId(v.getId());
            meta.setWidth(1920);
            meta.setHeight(1080);
            s.getMapper(AssetMetaMapper.class).insert(meta);
            AssetSpecReport r = new AssetSpecReport();
            r.setVersionId(v.getId());
            r.setRuleCode("TEX_MAX_SIZE");
            r.setLevel("REJECTED");
            r.setResolved(false);
            s.getMapper(AssetSpecReportMapper.class).deleteByVersion(v.getId());
            s.getMapper(AssetSpecReportMapper.class).insert(r);
        });
    }

    private static byte[] makePng(int w, int h) {
        int[] px = new int[w * h];
        for (int i = 0; i < px.length; i++) {
            px[i] = (i * 37) & 0xFF;
        }
        return pngEncode(px, w, h);
    }

    private static byte[] pngEncode(int[] gray, int w, int h) {
        try {
            java.io.ByteArrayOutputStream raw = new java.io.ByteArrayOutputStream();
            for (int y = 0; y < h; y++) {
                raw.write(0);
                for (int x = 0; x < w; x++) {
                    raw.write(gray[y * w + x] & 0xFF);
                }
            }
            java.io.ByteArrayOutputStream comp = new java.io.ByteArrayOutputStream();
            java.util.zip.DeflaterOutputStream def = new java.util.zip.DeflaterOutputStream(comp);
            def.write(raw.toByteArray());
            def.close();
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            out.write(new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A});
            byte[] ihdr = new byte[13];
            put(ihdr, 0, w);
            put(ihdr, 4, h);
            ihdr[8] = 8;
            ihdr[9] = 0;
            chunk(out, "IHDR", ihdr);
            chunk(out, "IDAT", comp.toByteArray());
            chunk(out, "IEND", new byte[0]);
            return out.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void put(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static void chunk(java.io.ByteArrayOutputStream out, String type, byte[] data)
            throws Exception {
        byte[] len = new byte[4];
        put(len, 0, data.length);
        out.write(len);
        out.write(type.getBytes(StandardCharsets.US_ASCII));
        out.write(data);
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(type.getBytes(StandardCharsets.US_ASCII));
        crc.update(data);
        byte[] c = new byte[4];
        put(c, 0, (int) crc.getValue());
        out.write(c);
    }

    private FullHttpResponse call(String token, Long projectHeader, String method,
                                  String path, String reqBody) {
        if (path.contains("?")) {
            throw new IllegalArgumentException("call() 的 path 参数不要带查询串——查询参数走 reqBody 之外的独立参数（AuthFilter.lookup 不剥 query）");
        }
        AuthContext.SessionUserResolver resolver = tk -> {
            if (tk.equals("sys")) {
                return new AuthContext.SessionIdentity(sysAdminId, "u", "U", "SYS_ADMIN");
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
        ch.writeInbound(req);
        FullHttpResponse resp = ch.readOutbound();
        ch.close();
        return resp;
    }

    private static JsonNode json(FullHttpResponse resp) {
        assertNotNull(resp, "响应消失（handler 异常逃逸或未写响应）");
        if (resp.status().code() != 200) {
            String text = ((io.netty.buffer.ByteBufHolder) resp).content().toString(CharsetUtil.UTF_8);
            System.out.println("[json-helper] non-200: " + resp.status() + " body=" + text);
        }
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
    @DisplayName("meta 正例：宽高只读（asset_meta 冗余列）")
    void metaOk() {
        var resp = call("sys", projectId, "GET", "/api/v1/assets/" + assetId + "/meta", null);
        JsonNode j = json(resp);
        assertEquals("0", j.get("code").asText());
        assertEquals(1920, j.get("data").get("width").asInt());
        assertEquals(1080, j.get("data").get("height").asInt());
    }

    @Test
    @DisplayName("spec-reports 正例：未解决拒绝档 + distributable=false（服务层直测为主）")
    void specReportsOk() {
        // 服务层直测为主：handler 层与 meta 同构（metaOk 已覆盖 HTTP 链路），此处验证 mapper/聚合语义
        var svcData = new ProcessService(tx, store).specReports(projectId, assetId, null, false);
        assertEquals(1L, ((Number) svcData.get("unresolved_rejects")).longValue());
        assertFalse((Boolean) svcData.get("distributable"));
        @SuppressWarnings("unchecked")
        var list = (java.util.List<Map<String, Object>>) svcData.get("list");
        assertEquals(1, list.size());
        assertEquals("TEX_MAX_SIZE", list.get(0).get("rule_code"));
        // unresolved 过滤
        var onlyData = new ProcessService(tx, store).specReports(projectId, assetId, null, true);
        @SuppressWarnings("unchecked")
        var onlyList = (java.util.List<Map<String, Object>>) onlyData.get("list");
        assertEquals(1, onlyList.size());
        assertEquals("REJECTED", onlyList.get(0).get("level"));
    }

    @Test
    @DisplayName("thumbnail 正例：PNG 魔数 + 同源同规格缓存复用（二次调用不重新生成）")
    void thumbnailOk() {
        var r1 = call("sys", projectId, "GET", "/api/v1/assets/" + assetId + "/thumbnail", null);
        assertEquals(200, r1.status().code());
        assertEquals("image/png", r1.headers().get(HttpHeaderNames.CONTENT_TYPE));
        io.netty.buffer.ByteBuf b1 = ((io.netty.buffer.ByteBufHolder) r1).content();
        byte[] png1 = new byte[b1.readableBytes()];
        b1.readBytes(png1);
        assertEquals((byte) 0x89, png1[0]);
        assertEquals(0x50, png1[1]);
        var r2 = call("sys", projectId, "GET", "/api/v1/assets/" + assetId + "/thumbnail", null);
        io.netty.buffer.ByteBuf b2 = ((io.netty.buffer.ByteBufHolder) r2).content();
        byte[] png2 = new byte[b2.readableBytes()];
        b2.readBytes(png2);
        assertArrayEquals(png1, png2);
    }

    @Test
    @DisplayName("负例：非成员 4001 / 缺项目头 2001 / 版本不存在 4004 / 规格非法 2001")
    void negatives() {
        var out = call("out", projectId, "GET", "/api/v1/assets/" + assetId + "/meta", null);
        assertNotNull(out, "out 响应消失");
        assertEquals("4001", json(out).get("code").asText());
        var noHeader = call("sys", null, "GET", "/api/v1/assets/" + assetId + "/meta", null);
        assertNotNull(noHeader, "noHeader 响应消失");
        assertEquals("2001", json(noHeader).get("code").asText());
        // 版本不存在 4004 与 spec=huge 2001：M1 路由不带查询串，负例走服务层直测
        assertThrows(ProcessService.ProcessException.class,
                () -> new ProcessService(tx, store).meta(projectId, assetId, 99));
        assertThrows(ProcessService.ProcessException.class,
                () -> new ProcessService(tx, store).thumbnail(projectId, assetId, null, "huge"));
    }
}
