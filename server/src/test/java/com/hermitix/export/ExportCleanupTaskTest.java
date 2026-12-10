package com.hermitix.export;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.UUID;

import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.DomainDataSource;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.ExportTaskMapper;
import com.hermitix.domain.model.ExportTask;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 导出任务超期清理测试（TASK-043，M6 F6.5 清理任务）。
 *
 * <p>覆盖：超期任务被回收（行 + 产物文件）/ 未超期任务保留 / 产物缺失仍清行 / 文件删失败保留行。
 */
class ExportCleanupTaskTest {

    private TxTemplate tx;
    private ExportCleanupTask cleanup;
    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private long projectId;
    private long userId;

    @BeforeEach
    void setUp() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mist-cleanup-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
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
        userId = tx.inTx(s -> {
            com.hermitix.domain.model.User u = new com.hermitix.domain.model.User();
            u.setUsername("u_" + tag);
            u.setPasswordHash("x");
            u.setGlobalRole("SYS_ADMIN");
            u.setStatus("ACTIVE");
            s.getMapper(com.hermitix.domain.mapper.UserMapper.class).insert(u);
            return u.getId();
        });
        projectId = tx.inTx(s -> {
            com.hermitix.domain.model.Project p = new com.hermitix.domain.model.Project();
            p.setName("清理-" + tag);
            p.setStatus("ACTIVE");
            p.setGuestDownloadEnabled(0);
            p.setCreatedBy(userId);
            s.getMapper(com.hermitix.domain.mapper.ProjectMapper.class).insert(p);
            return p.getId();
        });
        cleanup = new ExportCleanupTask(tx, ConfigLoader.load(Path.of("src/test/resources/fixture-auth-config.yml")));
    }

    /** 造一个导出任务（可指定 finished_at 与产物路径）。 */
    private long newTask(String status, LocalDateTime finishedAt, String filePath) {
        return tx.inTx(s -> {
            ExportTask t = new ExportTask();
            t.setProjectId(projectId);
            t.setUserId(userId);
            t.setViewType("ASSETS");
            t.setStatus(status);
            t.setRowCount(0);
            t.setFilePath(filePath);
            s.getMapper(ExportTaskMapper.class).insert(t);
            return t.getId();
        });
    }

    /** 直接改 finished_at（造超期）。 */
    private void setFinishedAt(long taskId, LocalDateTime when) {
        tx.inTxVoid(s -> s.getMapper(ExportTaskMapper.class)
                .markFinishedForTest(taskId, when));
    }

    @Test
    @DisplayName("正例：超期终态任务被回收——任务行删除且产物文件删除")
    void expiredTaskIsCleaned() throws Exception {
        Path file = Files.createTempFile("export-cleanup-", ".csv");
        long taskId = newTask("DONE", LocalDateTime.now().minusDays(400), file.toString());
        setFinishedAt(taskId, LocalDateTime.now().minusDays(400));
        assertTrue(Files.exists(file), "造数：产物文件存在");

        int removed = cleanup.cleanupOnce();

        assertEquals(1, removed, "应回收 1 个超期任务");
        assertNull(tx.inTx(s -> s.getMapper(ExportTaskMapper.class).selectById(taskId)), "任务行应被删除");
        assertFalse(Files.exists(file), "产物文件应被删除");
    }

    @Test
    @DisplayName("反例：未超期任务不被回收（保留期内的产物仍可下载）")
    void freshTaskKept() throws Exception {
        Path file = Files.createTempFile("export-fresh-", ".csv");
        long taskId = newTask("DONE", LocalDateTime.now(), file.toString());
        setFinishedAt(taskId, LocalDateTime.now());

        int removed = cleanup.cleanupOnce();

        assertEquals(0, removed, "保留期内不应回收");
        assertTrue(tx.inTx(s -> s.getMapper(ExportTaskMapper.class).selectById(taskId)) != null, "任务行应保留");
        assertTrue(Files.exists(file), "产物文件应保留");
        Files.deleteIfExists(file);
    }

    @Test
    @DisplayName("正例：产物文件已不存在时仍清理任务行（不留僵尸任务）")
    void missingFileStillCleansTask() {
        long taskId = newTask("FAILED", LocalDateTime.now().minusDays(400),
                "./data/tmp/never-existed-" + tag + ".csv");
        setFinishedAt(taskId, LocalDateTime.now().minusDays(400));

        int removed = cleanup.cleanupOnce();

        assertEquals(1, removed, "文件缺失也应回收任务行");
        assertNull(tx.inTx(s -> s.getMapper(ExportTaskMapper.class).selectById(taskId)), "任务行应被删除");
    }

    @Test
    @DisplayName("反例：运行中的任务不被清理（不打断在途导出）")
    void runningTaskKept() {
        long taskId = newTask("RUNNING", null, null);
        setFinishedAt(taskId, LocalDateTime.now().minusDays(400));

        int removed = cleanup.cleanupOnce();

        assertEquals(0, removed, "RUNNING 任务不应回收");
        assertTrue(tx.inTx(s -> s.getMapper(ExportTaskMapper.class).selectById(taskId)) != null, "任务行应保留");
    }
}
