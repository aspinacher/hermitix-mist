package com.hermitix.api;

import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.DomainDataSource;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.SessionMapper;
import com.hermitix.domain.mapper.UserMapper;
import com.hermitix.domain.model.Session;
import com.hermitix.domain.model.User;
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
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 保活/版本/健康端点服务测试（TASK-006，20 §四 4.4~4.6 契约）。
 * 覆盖：ping 续期（expire_at 顺延）/1004/1005；version 读 system_config（无硬编码）；
 * health 聚合（mysql up + storage degraded-M0 未接线，无失败码）。
 */
class OpsServiceTest {

    private TxTemplate tx;
    private PingService ping;
    private VersionService version;
    private HealthService health;
    private JdbcDataSource ds;
    private final String uname = "u_" + UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void setUp() throws Exception {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mist-ops;MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        PasswordHasher hasher = new PasswordHasher(4);
        AuthService auth = new AuthService(cfg, tx, hasher, () -> (s, u, a, t, i, p, d) -> { });
        ping = new PingService(cfg, tx);
        version = new VersionService(tx);
        health = new HealthService(tx,
                () -> new HealthService.ComponentHealth("degraded", null));
        // 造用户+会话（直插，绕过登录计数链路）
        tx.inTxVoid(s -> {
            UserMapper m = s.getMapper(UserMapper.class);
            User u = new User();
            u.setUsername(uname);
            u.setPasswordHash(hasher.hash("passw0rd"));
            u.setGlobalRole("USER");
            u.setStatus("ACTIVE");
            m.insert(u);
            Session ses = new Session();
            ses.setToken("tok_" + UUID.randomUUID().toString().replace("-", ""));
            ses.setUserId(u.getId());
            ses.setExpireAt(LocalDateTime.now().plusHours(6));
            ses.setClientInfo("fixture");
            s.getMapper(SessionMapper.class).insert(ses);
        });
    }

    @AfterEach
    void tearDown() throws java.sql.SQLException {
        try (SqlSession s = tx.factory().openSession()) {
            s.getConnection().createStatement().execute("DROP ALL OBJECTS");
        }
    }

    @Test
    @DisplayName("ping：三件套数据 + expire_at 顺延（20 §4.4 续期口径）")
    void pingRenews() {
        // 取真实 token：直接从库里第一条 session
        String tk = tx.inTx(s -> {
            java.util.List<Session> list = s.getMapper(SessionMapper.class).selectAllByUser(
                    s.getMapper(UserMapper.class).selectByUsername(uname).getId());
            return list.isEmpty() ? null : list.get(0).getToken();
        });
        assertNotNull(tk);
        LocalDateTime before = tx.inTx(s -> s.getMapper(SessionMapper.class).selectByToken(tk).getExpireAt());
        Map<String, Object> data = ping.ping(tk);
        assertEquals(30, data.get("heartbeat_interval"), "心跳间隔读配置（fixture 30s）");
        assertNotNull(data.get("server_time"));
        LocalDateTime after = tx.inTx(s -> s.getMapper(SessionMapper.class).selectByToken(tk).getExpireAt());
        assertTrue(after.isAfter(before), "每次成功调用顺延 expire_at");
    }

    @Test
    @DisplayName("ping：无效 token 1004 / 过期 token 1004（失效合并 20 §3.1）")
    void pingAuthFailures() {
        AuthService.AuthException ex1 = assertThrows(AuthService.AuthException.class,
                () -> ping.ping("nope"));
        assertEquals("1004", ex1.code());
        // 造过期会话
        String tk = tx.inTx(s -> {
            SessionMapper sm = s.getMapper(SessionMapper.class);
            Session ses = new Session();
            ses.setToken("exp_" + UUID.randomUUID().toString().replace("-", ""));
            ses.setUserId(s.getMapper(UserMapper.class).selectByUsername(uname).getId());
            ses.setExpireAt(LocalDateTime.now().minusMinutes(1));
            ses.setClientInfo("fixture");
            sm.insert(ses);
            return ses.getToken();
        });
        AuthService.AuthException ex2 = assertThrows(AuthService.AuthException.class,
                () -> ping.ping(tk));
        assertEquals("1004", ex2.code());
    }

    @Test
    @DisplayName("version：值全部读 system_config（20 §4.5，无硬编码）")
    void versionFromConfig() {
        Map<String, Object> data = version.version();
        assertEquals("0.1.0-SNAPSHOT", data.get("current_version"));
        assertEquals("0.1.0-SNAPSHOT", data.get("min_compatible_version"));
        assertEquals("http://127.0.0.1:8760/dist", data.get("download_url"));
        assertNull(data.get("checksum"), "夹具未配 checksum 键时不输出");
    }

    @Test
    @DisplayName("version：缺必填键→5001（读配置失败）")
    void versionMissingKey() {
        tx.inTxVoid(s -> s.getMapper(com.hermitix.domain.mapper.SystemConfigMapper.class)
                .deleteByKey("release.current-version"));
        AuthService.AuthException ex = assertThrows(AuthService.AuthException.class,
                () -> version.version());
        assertEquals("5001", ex.code());
    }

    @Test
    @DisplayName("health：mysql up + storage degraded（M0 未接线）→ 总 degraded，无失败码")
    void healthAggregation() {
        Map<String, Object> data = health.health();
        assertEquals("degraded", data.get("status"), "storage 未接线→总体 degraded");
        @SuppressWarnings("unchecked")
        Map<String, Object> comps = (Map<String, Object>) data.get("components");
        @SuppressWarnings("unchecked")
        Map<String, Object> mysql = (Map<String, Object>) comps.get("mysql");
        assertEquals("up", mysql.get("status"));
        assertNotNull(mysql.get("latency_ms"), "mysql 探活实测延迟");
        @SuppressWarnings("unchecked")
        Map<String, Object> storage = (Map<String, Object>) comps.get("storage");
        assertEquals("degraded", storage.get("status"));
        assertNull(storage.get("latency_ms"), "未接线探针不测延迟");
    }
}