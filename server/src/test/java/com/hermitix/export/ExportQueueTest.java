package com.hermitix.export;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 导出队列单元测试（TASK-039，M6 F6.3 导出异步化）。
 *
 * <p>覆盖：正常消费 / 队列满显式拒绝 / 未启动拒绝提交 / 停机不再收单。
 */
class ExportQueueTest {

    /** 构造一个空任务（不入队成功与否由被测行为决定）。 */
    private static ExportQueue.ExportJob job(long id) {
        return new ExportQueue.ExportJob() {
            @Override
            public long taskId() {
                return id;
            }

            @Override
            public void run() {
                // no-op（仅验证入队语义）
            }
        };
    }

    @Test
    @DisplayName("正例：启动后任务被消费（执行体被调用）")
    void workerConsumesSubmittedJob() throws Exception {
        ExportQueue q = new ExportQueue();
        q.start();
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        q.submit(new ExportQueue.ExportJob() {
            @Override
            public long taskId() {
                return 1L;
            }

            @Override
            public void run() {
                latch.countDown();
            }
        });
        assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS), "任务应被 worker 消费");
        assertEquals(1L, q.submittedCount(), "累计提交数");
        q.shutdown(1000);
    }

    @Test
    @DisplayName("反例：队列满时显式拒绝（不静默丢弃任务）")
    void queueFullRejectedExplicitly() {
        ExportQueue q = new ExportQueue();
        q.start();
        // 阻塞消费线程——保证队列不被消费掉
        java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        q.submit(new ExportQueue.ExportJob() {
            @Override
            public long taskId() {
                return 0L;
            }

            @Override
            public void run() {
                try {
                    gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        // 填满到容量上限（64）
        int submitted = 1;
        while (submitted < 200) {
            try {
                q.submit(job(submitted));
                submitted++;
            } catch (ExportQueue.QueueFullException ex) {
                break;
            }
        }
        assertThrows(ExportQueue.QueueFullException.class, () -> q.submit(job(999)),
                "队列满应显式拒绝");
        gate.countDown();
        q.shutdown(1000);
    }

    @Test
    @DisplayName("反例：队列未启动时提交被拒（不静默丢任务）")
    void submitBeforeStartRejected() {
        ExportQueue q = new ExportQueue();
        assertThrows(ExportQueue.QueueFullException.class, () -> q.submit(job(1)),
                "未启动应拒绝提交");
    }

    @Test
    @DisplayName("正例：停机后不再收单（优雅关闭）")
    void shutdownStopsAccepting() {
        ExportQueue q = new ExportQueue();
        q.start();
        q.shutdown(1000);
        assertThrows(ExportQueue.QueueFullException.class, () -> q.submit(job(1)),
                "停机后应拒绝提交");
    }
}
