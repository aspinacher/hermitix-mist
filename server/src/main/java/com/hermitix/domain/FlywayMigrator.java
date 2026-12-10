package com.hermitix.domain;

import com.hermitix.config.ConfigLoader;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Flyway 迁移执行器（M0，TASK-002/010 衔接：V1__init_schema/V2__seed_dict 自动执行）。
 *
 * <p>职责（01 §11.7 DoD-7）：启动期按 filesystem 位置执行 db/migration 下全部脚本，
 * 成功/失败计数与 history 登记留痕；失败即启动失败（schema 不完整时域层不可用，
 * 显式失败优于带病运行——与 ConfigLoader 的 fail-fast 口径一致）。
 *
 * <p>位置外置（反硬编码）：db.migration-location 配置键，默认 db/migration（相对工作目录）。
 */
public final class FlywayMigrator {

    private static final Logger LOG = LoggerFactory.getLogger(FlywayMigrator.class);

    private FlywayMigrator() {
    }

    /**
     * 执行迁移（阻塞至完成）。
     *
     * @return 本次执行的迁移脚本数（0=已是最新）
     * @throws IllegalStateException 迁移失败（schema 不一致）——调用方按启动失败处理
     */
    public static int migrate(ConfigLoader config) {
        String location = config.getString("db.migration-location");
        Flyway flyway = Flyway.configure()
                .dataSource(
                        config.getString("mysql.url"),
                        config.getString("mysql.user"),
                        config.getString("mysql.password"))
                .locations("filesystem:" + location)
                .table("flyway_schema_history")
                .load();
        try {
            int executed = flyway.migrate().migrationsExecuted;
            MigrationInfo current = flyway.info().current();
            LOG.info("Flyway 迁移完成: 本次执行 {} 个脚本，当前版本 {}", executed,
                    current == null ? "(无)" : current.getVersion().getVersion());
            return executed;
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Flyway 迁移失败（schema 未就绪，拒绝启动）: " + ex.getMessage(), ex);
        }
    }
}