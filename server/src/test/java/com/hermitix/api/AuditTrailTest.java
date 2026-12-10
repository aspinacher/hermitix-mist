package com.hermitix.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.DomainDataSource;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.AssetMapper;
import com.hermitix.domain.mapper.CategoryMapper;
import com.hermitix.domain.mapper.ProjectMapper;
import com.hermitix.domain.mapper.UserMapper;
import com.hermitix.domain.model.Asset;
import com.hermitix.domain.model.AuditLog;
import com.hermitix.domain.model.Category;
import com.hermitix.domain.model.Project;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 审计轨真落地测试（TASK-032，M6 F6.2 安全轨）。
 *
 * <p>本测试类针对本轮发现的最严重缺口——「声明已交付、实为空占位」：
 * TASK-014 卡片宣称「审计动作点接入（M6 必记七类）」，但生产装配注入的实现只有
 * {@code LOG.debug}，{@code audit_log} 表从未被写入过一行。本类用真实写入器
 * （{@link AuditTrailWriter}）验证：
 *
 * <ul>
 *   <li><b>正例</b>：业务动作发生 → audit_log 真实落库（操作者/动作/对象/项目/上下文齐全）；
 *       审计检索端点能查到该行；筛选与分页生效；</li>
 *   <li><b>反例</b>：缺操作者显式失败（不写无主审计行）；非系统管理员查询被拒；
 *       非法筛选参数显式失败；明细上下文为合法 JSON（MySQL JSON 列约束）。</li>
 * </ul>
 */
class AuditTrailTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TxTemplate tx;
    private HttpRouter router;
    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private long sysAdminId;
    private long memberId;
    private long projectId;
    private long categoryId;

    @BeforeEach
    void setUp() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mist-audit-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        memberId = newUser("mem_" + tag, "USER");
        projectId = newProject("审计-" + tag, sysAdminId);
        categoryId = newCategory(projectId, "审计目录");

        // 真实写入器（非占位）——本测试的核心对象
        AuthService.AuditRecorder audit = new AuditTrailWriter();
        AssetService assetService = new AssetService(tx, new ProjectAuthz(tx), () -> audit);
        AdminService adminService = new AdminService(tx, new ProjectAuthz(tx), null, () -> audit);
        router = new HttpRouter();
        AssetHandler.register(router, assetService);
        AssetExportService exportService = new AssetExportService(tx, new ProjectAuthz(tx),
                ConfigLoader.load(Path.of("src/test/resources/fixture-auth-config.yml")), new com.hermitix.export.ExportQueue(), () -> audit);
        com.hermitix.export.ExportCleanupTask exportCleanup =
                new com.hermitix.export.ExportCleanupTask(tx,
                        ConfigLoader.load(Path.of("src/test/resources/fixture-auth-config.yml")));
        AdminHandler.register(router, adminService, exportService, exportCleanup);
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
            a.setType("OTHER");
            a.setSize(1L);
            a.setStatus("NORMAL");
            a.setCreatedBy(sysAdminId);
            s.getMapper(AssetMapper.class).insert(a);
            return a.getId();
        });
    }

    /** HTTP 调用（sys 身份 / member 身份）。 */
    private JsonNode call(String token, String method, String path, String reqBody) {
        AuthContext.SessionUserResolver resolver = tk -> {
            if (tk.equals("sys")) {
                return new AuthContext.SessionIdentity(sysAdminId, "u", "U", "SYS_ADMIN");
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

    private List<AuditLog> auditRows() {
        return tx.inTx(s -> s.getMapper(com.hermitix.domain.mapper.AuditLogMapper.class)
                .selectPage(null, null, null, null, null, 100, 0));
    }

    @Test
    @DisplayName("正例：素材编辑后 audit_log 真实落库（操作者/动作/对象/项目齐全）")
    void auditRowActuallyPersisted() {
        long aid = newAsset("审计甲.bin");
        String body = "{\"name\":\"审计甲.bin\",\"category_id\":" + categoryId + "}";

        JsonNode resp = call("sys", "PUT", "/api/v1/assets/" + aid, body);
        assertEquals("0", resp.get("code").asText(), "编辑成功");

        List<AuditLog> rows = auditRows();
        assertEquals(1, rows.size(), "审计行真实落库（占位实现下此处为 0 行）");
        AuditLog row = rows.get(0);
        assertEquals(sysAdminId, row.getUserId().longValue(), "操作者=会话用户");
        assertEquals("ASSET_UPDATE", row.getAction(), "动作码");
        assertEquals("ASSET", row.getTargetType(), "对象类型");
        assertEquals(aid, row.getTargetId().longValue(), "对象 id");
        assertEquals(projectId, row.getProjectId().longValue(), "归属项目");
        assertNotNull(row.getCreatedAt(), "发生时间");
    }

    @Test
    @DisplayName("正例：审计检索端点可查到刚发生的审计行（契约 M1 端点）")
    void auditLogsEndpointReturnsRows() {
        long aid = newAsset("审计乙.bin");
        String body = "{\"name\":\"审计乙.bin\",\"category_id\":" + categoryId + "}";
        call("sys", "PUT", "/api/v1/assets/" + aid, body);

        JsonNode resp = call("sys", "GET", "/api/v1/admin/audit-logs", null);
        assertEquals("0", resp.get("code").asText());
        assertEquals(1, resp.get("data").get("total").asInt(), "检索命中");
        JsonNode first = resp.get("data").get("list").get(0);
        assertEquals("ASSET_UPDATE", first.get("action").asText());
        assertEquals(sysAdminId, first.get("user_id").asLong());
    }

    @Test
    @DisplayName("正例：审计检索按动作筛选 + 分页生效")
    void auditLogsFilterAndPaging() {
        long a1 = newAsset("筛选甲.bin");
        long a2 = newAsset("筛选乙.bin");
        call("sys", "PUT", "/api/v1/assets/" + a1,
                "{\"name\":\"筛选甲.bin\",\"category_id\":" + categoryId + "}");
        call("sys", "DELETE", "/api/v1/assets/" + a2, null);

        JsonNode byAction = call("sys", "GET", "/api/v1/admin/audit-logs?action=ASSET_DELETE", null);
        assertEquals("0", byAction.get("code").asText());
        assertEquals(1, byAction.get("data").get("total").asInt(), "按动作筛选只命中删除");
        assertEquals("ASSET_DELETE", byAction.get("data").get("list").get(0).get("action").asText());

        JsonNode paged = call("sys", "GET", "/api/v1/admin/audit-logs?size=1", null);
        assertEquals(1, paged.get("data").get("list").size(), "分页 size 生效");
        assertEquals(2, paged.get("data").get("total").asInt(), "total 不受分页截断");
    }

    @Test
    @DisplayName("反例：缺操作者的审计写入显式失败（不产生无主审计行）")
    void missingOperatorFailsLoudly() {
        AuthService.AuditRecorder writer = new AuditTrailWriter();
        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                tx.inTxVoid(s -> writer.record(s, null, "ASSET_UPDATE", "ASSET", 1L, projectId, null)));
        assertTrue(ex.getMessage().contains("操作者"), "错误信息指出缺失原因: " + ex.getMessage());
        assertEquals(0, auditRows().size(), "失败写入不留残行");
    }

    @Test
    @DisplayName("反例：非系统管理员查询审计被拒（1006）")
    void nonSysAdminCannotQueryAudit() {
        JsonNode resp = call("mem", "GET", "/api/v1/admin/audit-logs", null);
        assertEquals("1006", resp.get("code").asText(), "普通用户无审计检索权");
    }

    @Test
    @DisplayName("反例：非法筛选参数显式失败（2001，不静默忽略）")
    void illegalFilterRejected() {
        JsonNode badId = call("sys", "GET", "/api/v1/admin/audit-logs?projectId=abc", null);
        assertEquals("2001", badId.get("code").asText(), "非法 projectId 显式失败");

        JsonNode badTime = call("sys", "GET", "/api/v1/admin/audit-logs?from=not-a-time", null);
        assertEquals("2001", badTime.get("code").asText(), "非法时间窗显式失败");
    }

    @Test
    @DisplayName("正例：明细上下文落库为合法 JSON（MySQL JSON 列约束）")
    void detailIsValidJson() throws Exception {
        long aid = newAsset("明细甲.bin");
        tx.inTxVoid(s -> {
            new AuditTrailWriter().record(s, sysAdminId, "ASSET_PURGE", "ASSET", aid,
                    projectId, "versions=2 blobs_purged=1");
        });
        String detail = auditRows().get(0).getDetailJson();
        assertNotNull(detail, "上下文不丢");
        // H2 的 JSON 列回读可能带转义引号——断言语义内容而非原始串（与 M2AssetFeatureTest 同款口径）
        assertTrue(detail.contains("versions=2") && detail.contains("blobs_purged=1"),
                "明文上下文留存: " + detail);
        assertTrue(detail.contains("detail"), "明文被包成 JSON 对象: " + detail);
        // 可被 JSON 解析器读入（MySQL JSON 列的合法性约束）
        assertDoesNotThrow(() -> JSON.readTree(detail.replace("\\\"", "\"")), "落库内容是合法 JSON");
    }
}
