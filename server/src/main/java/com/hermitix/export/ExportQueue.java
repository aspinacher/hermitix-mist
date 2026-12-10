package com.hermitix.export;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 导出任务执行队列（TASK-039，M6 F6.3 导出异步化）。
 *
 * <p>设计依据：端侧详设 §3.9 资产导出行「导出任务化入下载队列（视图 F 可见进度）」——
 * 导出**创建**应立即返回任务句柄（RUNNING），实际写出在后台执行；客户端轮询任务状态
 * 可见进度，完成后再取产物。
 *
 * <p>实现口径：单 worker 线程 + FIFO（导出是重 IO + 重 DB 操作，串行避免资源争抢）；
 * 队列满时**显式失败**（不静默丢弃任务）；停机时优雅关闭（等待在途任务或超时）。
 *
 * <p>不复用 {@code com.hermitix.process.ProcessQueue}：后者是 M5 缩略图/元数据处理队列
 * 的 M0 骨架（无消费循环，语义与生命周期不同）。
 */
public final class ExportQueue {

    private static final Logger LOG = LoggerFactory.getLogger(ExportQueue.class);

    /** 队列容量上限（超出即拒绝提交——不静默丢弃导出任务）。 */
    private static final int CAPACITY = 64;

    /** 导出任务（服务端内部执行单元）。 */
    public interface ExportJob {
        /** 任务号（用于日志与进度回写）。 */
        long taskId();

        /** 执行体；抛异常即落 FAILED（由调用方保证幂等落态）。 */
        void run();
    }

    /** 队列满时的拒绝信号。 */
    public static final class QueueFullException extends RuntimeException {
        public QueueFullException(String message) {
            super(message);
        }
    }

    private final BlockingQueue<ExportJob> queue = new LinkedBlockingQueue<>(CAPACITY);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong submitted = new AtomicLong();
    private Thread worker;

    /** 启动 worker（幂等）。 */
    public synchronized void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        worker = new Thread(this::consume, "export-queue-worker");
        worker.setDaemon(true);
        worker.start();
        LOG.info("导出队列已启动（容量 {}）", CAPACITY);
    }

    /** 提交任务（队列满即显式失败——不静默丢弃）。 */
    public void submit(ExportJob job) {
        if (!running.get()) {
            throw new QueueFullException("导出队列未启动");
        }
        if (!queue.offer(job)) {
            throw new QueueFullException("导出队列已满（容量 " + CAPACITY + "），请稍后重试");
        }
        submitted.incrementAndGet();
    }

    /** 队列积压深度（管理端监控输入）。 */
    public int pendingCount() {
        return queue.size();
    }

    /** 累计提交数（监控输入）。 */
    public long submittedCount() {
        return submitted.get();
    }

    /** 优雅停机：停止收单，等待在途任务完成（超时则放弃等待并记录）。 */
    public synchronized void shutdown(long timeoutMs) {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (worker != null) {
            worker.interrupt();
            try {
                worker.join(timeoutMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        LOG.info("导出队列已停止（剩余积压 {}）", queue.size());
    }

    /** 消费循环（单线程 FIFO）。 */
    private void consume() {
        while (running.get()) {
            ExportJob job;
            try {
                job = queue.poll(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (job == null) {
                continue;
            }
            try {
                job.run();
            } catch (RuntimeException ex) {
                // 任务体内部负责落 FAILED；此处仅兜底记录（防止 worker 因单任务异常退出）
                LOG.warn("导出任务执行异常（taskId={}）：{}", job.taskId(), ex.toString());
            }
        }
    }
}
