package com.hermitix.api;

import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.DomainDataSource;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.UserMapper;
import com.hermitix.domain.model.User;
import com.hermitix.net.AuthContext;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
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
 * 项目领域服务测试（TASK-015，M2 F2.1/F2.2/F2.3/F2.5；TC 预挂场景 5/6/8）。
 *
 * <p>H2 夹具（user/project/project_member）+ 审计占位 recorder。
 * 覆盖：创建（权限/重名/管理员不存在禁用）/列表（管理员全量+成员 mine 标记+分页）/
 * 设置（越权 1006/名称占用 3004）/归档（重复归档 3001）/成员四操作（身份唯一/最后管理员保底）。
 */
class ProjectServiceTest {

    private TxTemplate tx;
    private ProjectService service;
    private JdbcDataSource ds;
    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private long sysAdminId;
    private long memberId;
    private long adminId;

    private static AuthContext ctxOf(long userId, String globalRole) {
        return AuthContext.session("tok-" + userId,
                new AuthContext.SessionIdentity(userId, "u" + userId, "U" + userId, globalRole),
                null);
    }

    @BeforeEach
    void setUp() throws Exception {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mist-project-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        ConfigLoader cfg = ConfigLoader.load(Path.of("src/test/resources/fixture-auth-config.yml"));
        service = new ProjectService(tx, 20, () -> (session, operator, action, t, id, pid, detail) -> { });
        sysAdminId = tx.inTx(s -> {
            UserMapper users = s.getMapper(UserMapper.class);
            User u = new User();
            u.setUsername("sys_" + tag);
            u.setPasswordHash("x");
            u.setDisplayName("系统管理员");
            u.setGlobalRole("SYS_ADMIN");
            u.setStatus("ACTIVE");
            users.insert(u);
            return u.getId();
        });
        memberId = tx.inTx(s -> {
            UserMapper users = s.getMapper(UserMapper.class);
            User u = new User();
            u.setUsername("mem_" + tag);
            u.setPasswordHash("x");
            u.setDisplayName("成员");
            u.setGlobalRole("USER");
            u.setStatus("ACTIVE");
            users.insert(u);
            return u.getId();
        });
        adminId = tx.inTx(s -> {
            UserMapper users = s.getMapper(UserMapper.class);
            User u = new User();
            u.setUsername("padmin_" + tag);
            u.setPasswordHash("x");
            u.setDisplayName("项目管理员");
            u.setGlobalRole("USER");
            u.setStatus("ACTIVE");
            users.insert(u);
            return u.getId();
        });
    }

    @AfterEach
    void tearDown() {
        // 内存库随测试进程即弃；用户名带 tag 不撞车，无需清理
    }

    private long createProject(String name, long adminUserId) {
        Map<String, Object> data = service.create(ctxOf(sysAdminId, "SYS_ADMIN"), name,
                "desc-" + name, adminUserId);
        return ((Number) data.get("id")).longValue();
    }

    @Test
    @DisplayName("创建：系统管理员成功（含管理员成员轨）")
    void createOk() {
        long pid = createProject("P-" + tag, adminId);
        assertTrue(pid > 0);
        List<Map<String, Object>> members = service.members(ctxOf(sysAdminId, "SYS_ADMIN"), pid);
        assertEquals(1, members.size());
        assertEquals(adminId, ((Number) members.get(0).get("user_id")).longValue());
        assertEquals("PROJECT_ADMIN", members.get(0).get("role"));
    }

    @Test
    @DisplayName("创建：非系统管理员 1006")
    void createForbidden() {
        ProjectService.ProjectException ex = assertThrows(ProjectService.ProjectException.class,
                () -> service.create(ctxOf(memberId, "USER"), "X-" + tag, "d", memberId));
        assertEquals("1006", ex.code());
    }

    @Test
    @DisplayName("创建：重名 3004；管理员不存在 4005；管理员禁用 4005")
    void createRejections() {
        createProject("DUP-" + tag, adminId);
        ProjectService.ProjectException dup = assertThrows(ProjectService.ProjectException.class,
                () -> service.create(ctxOf(sysAdminId, "SYS_ADMIN"), "DUP-" + tag, "d", adminId));
        assertEquals("3004", dup.code());

        ProjectService.ProjectException noUser = assertThrows(ProjectService.ProjectException.class,
                () -> service.create(ctxOf(sysAdminId, "SYS_ADMIN"), "N-" + tag, "d", 999999L));
        assertEquals("4005", noUser.code());

        long disabledId = tx.inTx(s -> {
            UserMapper users = s.getMapper(UserMapper.class);
            User u = new User();
            u.setUsername("dis_" + tag);
            u.setPasswordHash("x");
            u.setGlobalRole("USER");
            u.setStatus("DISABLED");
            users.insert(u);
            return u.getId();
        });
        ProjectService.ProjectException disabled = assertThrows(ProjectService.ProjectException.class,
                () -> service.create(ctxOf(sysAdminId, "SYS_ADMIN"), "DD-" + tag, "d", disabledId));
        assertEquals("4005", disabled.code());
    }

    @Test
    @DisplayName("列表：系统管理员全量；成员只见我加入的且 mine=true")
    void listViews() {
        long p1 = createProject("L1-" + tag, adminId);
        long p2 = createProject("L2-" + tag, adminId);
        Map<String, Object> adminView = service.list(ctxOf(sysAdminId, "SYS_ADMIN"), 1, 10);
        assertEquals(2L, ((Number) adminView.get("total")).longValue());

        service.addMember(ctxOf(sysAdminId, "SYS_ADMIN"), p1, memberId, "PROJECT_MEMBER");
        Map<String, Object> memberView = service.list(ctxOf(memberId, "USER"), 1, 10);
        assertEquals(1L, ((Number) memberView.get("total")).longValue());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) memberView.get("list");
        assertEquals(p1, ((Number) items.get(0).get("id")).longValue());
        assertEquals(true, items.get(0).get("mine"));
    }

    @Test
    @DisplayName("设置：项目管理员可改；越权成员 1006；改重名 3004")
    void settings() {
        long pid = createProject("S-" + tag, adminId);
        service.addMember(ctxOf(sysAdminId, "SYS_ADMIN"), pid, memberId, "PROJECT_MEMBER");

        Map<String, Object> data = service.updateSettings(ctxOf(adminId, "USER"), pid,
                "S2-" + tag, "新描述", 1);
        assertEquals("S2-" + tag, data.get("name"));
        assertEquals(1, data.get("guest_download_enabled"));

        ProjectService.ProjectException noPerm = assertThrows(ProjectService.ProjectException.class,
                () -> service.updateSettings(ctxOf(memberId, "USER"), pid, "S3-" + tag, "d", 0));
        assertEquals("1006", noPerm.code());

        long other = createProject("O-" + tag, adminId);
        ProjectService.ProjectException taken = assertThrows(ProjectService.ProjectException.class,
                () -> service.updateSettings(ctxOf(adminId, "USER"), pid, "O-" + tag, "d", 0));
        assertEquals("3004", taken.code());
    }

    @Test
    @DisplayName("归档：成功翻转；重复归档 3001")
    void archive() {
        long pid = createProject("A-" + tag, adminId);
        service.archive(ctxOf(adminId, "USER"), pid);
        ProjectService.ProjectException again = assertThrows(ProjectService.ProjectException.class,
                () -> service.archive(ctxOf(adminId, "USER"), pid));
        assertEquals("3001", again.code());
    }

    @Test
    @DisplayName("成员：添加/变更/移出全链；最后管理员保底；身份唯一")
    void memberLifecycle() {
        long pid = createProject("M-" + tag, adminId);

        // 非成员不可见成员列表（4001）
        ProjectService.ProjectException notMember = assertThrows(ProjectService.ProjectException.class,
                () -> service.members(ctxOf(memberId, "USER"), pid));
        assertEquals("4001", notMember.code());

        service.addMember(ctxOf(sysAdminId, "SYS_ADMIN"), pid, memberId, "PROJECT_MEMBER");
        ProjectService.ProjectException dupAdd = assertThrows(ProjectService.ProjectException.class,
                () -> service.addMember(ctxOf(sysAdminId, "SYS_ADMIN"), pid, memberId, "PROJECT_MEMBER"));
        assertEquals("3001", dupAdd.code());

        // 非法角色 2001
        ProjectService.ProjectException badRole = assertThrows(ProjectService.ProjectException.class,
                () -> service.addMember(ctxOf(sysAdminId, "SYS_ADMIN"), pid, memberId, "ROOT"));
        assertEquals("2001", badRole.code());

        // 最后一名管理员不可降级/移出
        ProjectService.ProjectException demote = assertThrows(ProjectService.ProjectException.class,
                () -> service.changeRole(ctxOf(sysAdminId, "SYS_ADMIN"), pid, adminId, "PROJECT_MEMBER"));
        assertEquals("3001", demote.code());

        // 提第二个管理员后，原管理员可降级
        service.changeRole(ctxOf(sysAdminId, "SYS_ADMIN"), pid, memberId, "PROJECT_ADMIN");
        service.changeRole(ctxOf(sysAdminId, "SYS_ADMIN"), pid, adminId, "PROJECT_MEMBER");

        // 移出成员；系统管理员视角只剩 member
        service.removeMember(ctxOf(sysAdminId, "SYS_ADMIN"), pid, adminId);
        List<Map<String, Object>> members = service.members(ctxOf(sysAdminId, "SYS_ADMIN"), pid);
        assertEquals(1, members.size());
        assertEquals(memberId, ((Number) members.get(0).get("user_id")).longValue());

        // 最后一名管理员不可移除
        ProjectService.ProjectException lastAdmin = assertThrows(ProjectService.ProjectException.class,
                () -> service.removeMember(ctxOf(sysAdminId, "SYS_ADMIN"), pid, memberId));
        assertEquals("3001", lastAdmin.code());
    }
}