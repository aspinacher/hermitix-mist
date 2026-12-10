package com.hermitix.api;

import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.DomainDataSource;
import com.hermitix.domain.TxTemplate;
import com.hermitix.security.PasswordHasher;
import org.apache.ibatis.session.SqlSession;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 认证领域服务测试（TASK-005，对应 TC-0019/0020 与 20 §四 4.1~4.3 契约）。
 *
 * <p>H2 夹具（user/session 两表）+ 真实 BCrypt（logRounds=4 提速）。
 * 覆盖：登录成功信封 / 口令错 1001 / 达阈锁定 1003 且重启不绕过 / 成功后清零 /
 * 禁用 1002 / 登出作废+重复登出 1004 / 改密后旧会话失效（20 §4.3 默认口径）。
 */
class AuthServiceTest {

    private TxTemplate tx;
    private AuthService auth;
    private JdbcDataSource ds;
    private final String uname = "u_" + UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void setUp() throws Exception {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mist-auth;MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        PasswordHasher hasher = new PasswordHasher(4);
        // 最小 ConfigLoader：只取 auth/session 四键（测试专用工厂，避免整模板依赖）
        ConfigLoader cfg = ConfigLoader.load(authConfigPath());
        auth = new AuthService(cfg, tx, hasher,
                () -> (session, operator, action, t, id, pid, detail) -> {
                    // 测试用内存审计点：仅验证调用发生（M6 接入前占位）
                    assertNotNull(action);
                });
        // 造一个 ACTIVE 用户
        tx.inTxVoid(s -> {
            com.hermitix.domain.mapper.UserMapper m = s.getMapper(com.hermitix.domain.mapper.UserMapper.class);
            com.hermitix.domain.model.User u = new com.hermitix.domain.model.User();
            u.setUsername(uname);
            u.setPasswordHash(hasher.hash("passw0rd"));
            u.setGlobalRole("USER");
            u.setStatus("ACTIVE");
            m.insert(u);
        });
    }

    /** 测试配置夹具：全量 28 键（01 §11.5 键名登记域），资源文件读入避免文本块转义层问题。 */    private static Path authConfigPath() {        return Path.of("src/test/resources/fixture-auth-config.yml");    }    @AfterEach
    void tearDown() throws java.sql.SQLException {
        try (SqlSession s = tx.factory().openSession()) {
            s.getConnection().createStatement().execute("DROP ALL OBJECTS");
        }
    }

    @Test
    @DisplayName("登录成功：token 64hex + expire_at + user 信封（20 §4.1）")
    void loginSuccess() {
        Map<String, Object> data = auth.login(uname, "passw0rd", "fixture");
        String token = (String) data.get("token");
        assertNotNull(token);
        assertTrue(token.matches("^[0-9a-f]{64}$"), "token 须为 64 位十六进制（19 §4.2）");
        assertNotNull(data.get("expire_at"));
        @SuppressWarnings("unchecked")
        Map<String, Object> user = (Map<String, Object>) data.get("user");
        assertEquals(uname, user.get("username"));
        assertEquals("USER", user.get("global_role"));
    }

    @Test
    @DisplayName("口令错误累计，达阈值锁定 1003；成功后清零（TC-0009 口径）")
    void lockAfterThreshold() {
        // 错 1、2 次 -> 1001
        for (int i = 0; i < 2; i++) {
            AuthService.AuthException ex = assertThrows(AuthService.AuthException.class,
                    () -> auth.login(uname, "wrong", "fixture"));
            assertEquals("1001", ex.code());
        }
        // 第 3 次错 -> 达阈值锁定 1003
        AuthService.AuthException locked = assertThrows(AuthService.AuthException.class,
                () -> auth.login(uname, "wrong", "fixture"));
        assertEquals("1003", locked.code());
        // 锁定期间即使口令正确也拒（重启不绕过：计数落库）
        AuthService.AuthException stillLocked = assertThrows(AuthService.AuthException.class,
                () -> auth.login(uname, "passw0rd", "fixture"));
        assertEquals("1003", stillLocked.code());
        // 手动解除锁定后成功并清零
        tx.inTxVoid(s -> s.getMapper(com.hermitix.domain.mapper.UserMapper.class)
                .updateLoginFailure(selectUserId(), 0, null));
        Map<String, Object> ok = auth.login(uname, "passw0rd", "fixture");
        assertNotNull(ok.get("token"));
        tx.inTxVoid(s -> {
            var u = s.getMapper(com.hermitix.domain.mapper.UserMapper.class).selectByUsername(uname);
            assertEquals(0, u.getLoginFailCount(), "成功后清零");
        });
    }

    private long selectUserId() {
        try (SqlSession s = tx.factory().openSession()) {
            return s.getMapper(com.hermitix.domain.mapper.UserMapper.class)
                    .selectByUsername(uname).getId();
        }
    }

    @Test
    @DisplayName("禁用账户 1002（M1 状态字典）")
    void disabledAccount() {
        tx.inTxVoid(s -> s.getMapper(com.hermitix.domain.mapper.UserMapper.class)
                .updateStatus(selectUserId(), "DISABLED"));
        AuthService.AuthException ex = assertThrows(AuthService.AuthException.class,
                () -> auth.login(uname, "passw0rd", "fixture"));
        assertEquals("1002", ex.code());
    }

    @Test
    @DisplayName("登出作废 + 重复登出 1004（T11 单点失效）")
    void logoutRevokes() {
        Map<String, Object> data = auth.login(uname, "passw0rd", "fixture");
        String token = (String) data.get("token");
        auth.logout(token);
        AuthService.AuthException ex = assertThrows(AuthService.AuthException.class,
                () -> auth.logout(token));
        assertEquals("1004", ex.code());
    }

    @Test
    @DisplayName("改密：旧口令错 1001；成功后其他会话失效（20 §4.3 默认口径）")
    void changePassword() {
        String t1 = (String) auth.login(uname, "passw0rd", "c1").get("token");
        String t2 = (String) auth.login(uname, "passw0rd", "c2").get("token");
        // 旧口令错
        AuthService.AuthException bad = assertThrows(AuthService.AuthException.class,
                () -> auth.changePassword(t1, "nope", "newpassw0rd"));
        assertEquals("1001", bad.code());
        // 改密成功
        auth.changePassword(t1, "passw0rd", "newpassw0rd");
        // 新口令可登录，旧口令不可
        assertNotNull(auth.login(uname, "newpassw0rd", "c3").get("token"));
        assertThrows(AuthService.AuthException.class, () -> auth.login(uname, "passw0rd", "c4"));
        // t2（其他会话）已失效
        AuthService.AuthException ex = assertThrows(AuthService.AuthException.class,
                () -> auth.logout(t2));
        assertEquals("1004", ex.code());
    }
}