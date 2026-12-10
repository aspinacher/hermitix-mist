package com.hermitix.export;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.ExportTaskMapper;
import com.hermitix.domain.model.ExportTask;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 导出任务超期清理（TASK-043，M6 F6.5 清理任务）。
 *
 * <p>设计依据：总体方案 §三「P2 清理任务（F6.5/F6.2/G-D04）… 保留期/调度均已外置」；
 * application.yml 的 export 段注释「导出产物目录（临时目录，超期由 F6.5 清理任务回收）」。
 *
 * <p>清理口径：终态（DONE/FAILED）且 finished_at 早于保留期的任务——先删产物文件，
 * **文件删除失败则跳过该任务并保留行**（不删行以免留下指向缺失文件的僵尸任务）；
 * 文件已不存在（被外部清理过）时仍删行（任务无产物可回收）。
 *
 * <p>调度：单线程 ScheduledExecutorService（清理是 IO + DB 混合，串行避免争抢）；
 * 停机时 shutdownNow。
 */
public final class ExportCleanupTask {

    private static final Logger LOG = LoggerFactory.getLogger(ExportCleanupTask.class);

    /** 单次清理扫描上限（避免一次删太多行拖长事务）。 */
    private static final int BATCH_LIMIT = 200;

    /** 产物保留期（天）——外置配置 export.retention-days，缺省 180。 */
    public static final int DEFAULT_RETENTION_DAYS = 180;

    /** 清理调度间隔（分钟）——外置配置 export.cleanup-interval-minutes，缺省 1440（一日一次）。 */
    public static final int DEFAULT_CLEANUP_INTERVAL_MINUTES = 1440;

    private final TxTemplate tx;
    private final ConfigLoader config;
    private ScheduledExecutorService scheduler;

    public ExportCleanupTask(TxTemplate tx, ConfigLoader config) {
        this.tx = tx;
        this.config = config;
    }

    /** 保留期（天）——配置优先，缺省 180。 */
    public int retentionDays() {
        return Math.max(1, config.getInt("export.retention-days", DEFAULT_RETENTION_DAYS));
    }

    /** 调度间隔（分钟）——配置优先，缺省 1440。 */
    public int cleanupIntervalMinutes() {
        return Math.max(1, config.getInt("export.cleanup-interval-minutes", DEFAULT_CLEANUP_INTERVAL_MINUTES));
    }

    /** 启动调度（幂等）。 */
    public synchronized void start() {
        if (scheduler != null) {
            return;
        }
        int interval = cleanupIntervalMinutes();
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "export-cleanup");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(
                this::cleanupQuietly,
                interval,
                interval,
                TimeUnit.MINUTES);
        LOG.info("导出清理任务已启动（保留期 {} 天，间隔 {} 分钟）", retentionDays(), interval);
    }

    /** 停机（立即停止调度）。 */
    public synchronized void shutdown() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    /** 调度入口：异常不外抛（不因清理失败终止调度）。 */
    private void cleanupQuietly() {
        try {
            int removed = cleanupOnce();
            if (removed > 0) {
                LOG.info("导出清理任务回收超期任务 {} 个", removed);
            }
        } catch (RuntimeException ex) {
            LOG.warn("导出清理任务执行异常: {}", ex.toString());
        }
    }

    /**
     * 执行一次清理（返回回收的任务数）——供调度与测试共用。
     *
     * <p>口径见类注释：先删产物文件再删任务行；文件删失败则跳过该任务。
     */
    public int cleanupOnce() {
        int days = retentionDays();
        LocalDateTime cutoff = LocalDateTime.now().minusDays(days);
        List<ExportTask> expired = tx.inTx(session -> session
                .getMapper(ExportTaskMapper.class)
                .selectExpired(cutoff, BATCH_LIMIT));
        int removed = 0;
        for (ExportTask task : expired) {
            String filePath = task.getFilePath();
            if (filePath != null && !filePath.isBlank()) {
                Path path = Path.of(filePath);
                try {
                    if (Files.exists(path) && !Files.deleteIfExists(path)) {
                        LOG.warn("导出产物删除失败（保留任务行）: taskId={} path={}", task.getId(), filePath);
                        continue;
                    }
                } catch (java.io.IOException ex) {
                    // 文件删不掉（权限/占用）——保留任务行，避免留下指向缺失文件的僵尸任务
                    LOG.warn("导出产物删除异常（保留任务行）: taskId={} err={}", task.getId(), ex.toString());
                    continue;
                }
            }
            int deleted = tx.inTx(session -> session
                    .getMapper(ExportTaskMapper.class)
                    .deleteById(task.getId()));
            if (deleted > 0) {
                removed++;
            }
        }
        return removed;
    }
}
