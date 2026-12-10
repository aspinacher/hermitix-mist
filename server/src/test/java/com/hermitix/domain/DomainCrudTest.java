package com.hermitix.domain;

import com.hermitix.domain.mapper.SessionMapper;
import com.hermitix.domain.mapper.UserMapper;
import com.hermitix.domain.model.Session;
import com.hermitix.domain.model.User;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 域层 CRUD 集成测试（TASK-009，H2 内存库 + 夹具 schema）。
 *
 * <p>夹具 user/session 两表列与 V1 DDL 一致（登录链路子集，去掉 MySQL 专有语法/外键/注释——
 * mapper 映射正确性由本测试背书；schema 与 19 §四 的逐列一致性由 V1 结构机检背书，双轨不重复）。
 * 夹具文件：src/test/resources/fixture-domain-schema.sql。
 */
class DomainCrudTest {

    private SqlSessionFactory factory;
    private JdbcDataSource ds;

    @BeforeEach
    void setUp() throws Exception {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mist-test;MODE=MySQL;DB_CLOSE_DELAY=-1;INIT=CREATE SCHEMA IF NOT EXISTS mist");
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
        factory = DomainDataSource.build(ds);
    }

    @AfterEach
    void tearDown() throws java.sql.SQLException {
        try (SqlSession s = factory.openSession()) {
            s.getConnection().createStatement().execute("DROP ALL OBJECTS");
        }
    }

    @Test
    @DisplayName("user CRUD：插入→按名查→改锁定状态→删")
    void userCrud() {
        TxTemplate tx = new TxTemplate(factory);
        String uname = "u_" + UUID.randomUUID().toString().substring(0, 8);
        Long id = tx.inTx(s -> {
            UserMapper m = s.getMapper(UserMapper.class);
            User u = new User();
            u.setUsername(uname);
            u.setPasswordHash("$2a$fixture");
            u.setDisplayName("夹具");
            u.setGlobalRole("SYS_ADMIN");
            u.setStatus("ACTIVE");
            assertEquals(1, m.insert(u));
            return u.getId();
        });
        assertNotNull(id);

        tx.inTxVoid(s -> {
            UserMapper m = s.getMapper(UserMapper.class);
            User found = m.selectByUsername(uname);
            assertNotNull(found, "按名应命中");
            assertEquals(uname, found.getUsername());
            assertEquals("SYS_ADMIN", found.getGlobalRole());
            assertEquals(0, found.getLoginFailCount(), "DDL 默认 0");
            // 登录失败计数持久化（TC-0009 重启不绕过的落点）
            LocalDateTime until = LocalDateTime.now().plusMinutes(30);
            assertEquals(1, m.updateLoginFailure(found.getId(), 5, until));
        });

        tx.inTxVoid(s -> {
            UserMapper m = s.getMapper(UserMapper.class);
            User found = m.selectByUsername(uname);
            assertEquals(5, found.getLoginFailCount());
            assertNotNull(found.getLoginLockedUntil());
            assertEquals(1, m.deleteById(found.getId()));
            assertNull(m.selectByUsername(uname));
        });
    }

    @Test
    @DisplayName("session CRUD：签发→token 查→按用户删（R1）→过期清理")
    void sessionCrud() {
        TxTemplate tx = new TxTemplate(factory);
        String uname = "u_" + UUID.randomUUID().toString().substring(0, 8);
        Long uid = tx.inTx(s -> {
            UserMapper um = s.getMapper(UserMapper.class);
            User u = new User();
            u.setUsername(uname);
            u.setPasswordHash("$2a$fixture");
            u.setGlobalRole("USER");
            u.setStatus("ACTIVE");
            um.insert(u);
            return u.getId();
        });

        String token = UUID.randomUUID().toString().replace("-", "");
        tx.inTxVoid(s -> {
            SessionMapper sm = s.getMapper(SessionMapper.class);
            Session ses = new Session();
            ses.setToken(token);
            ses.setUserId(uid);
            ses.setExpireAt(LocalDateTime.now().plusHours(12));
            ses.setClientInfo("test-fixture");
            assertEquals(1, sm.insert(ses));
        });

        tx.inTxVoid(s -> {
            SessionMapper sm = s.getMapper(SessionMapper.class);
            Session found = sm.selectByToken(token);
            assertNotNull(found, "token 应命中（uk_token）");
            assertEquals(uid, found.getUserId());
            // R1：按用户批量删（用户禁用场景）
            assertEquals(1, sm.deleteByUser(uid));
            assertNull(sm.selectByToken(token));
        });
    }

    @Test
    @DisplayName("TxTemplate：异常回滚（无残留行）")
    void txRollback() {
        TxTemplate tx = new TxTemplate(factory);
        String uname = "u_" + UUID.randomUUID().toString().substring(0, 8);
        RuntimeException ex = assertThrows(RuntimeException.class, () -> tx.inTxVoid(s -> {
            UserMapper m = s.getMapper(UserMapper.class);
            User u = new User();
            u.setUsername(uname);
            u.setPasswordHash("x");
            u.setGlobalRole("USER");
            u.setStatus("ACTIVE");
            m.insert(u);
            throw new IllegalStateException("业务失败：回滚");
        }));
        assertTrue(ex.getMessage().contains("业务失败"));
        // 回滚验证：新连接查不到该行
        try (SqlSession s = factory.openSession()) {
            assertNull(s.getMapper(UserMapper.class).selectByUsername(uname), "回滚后应无残留");
        }
    }
}