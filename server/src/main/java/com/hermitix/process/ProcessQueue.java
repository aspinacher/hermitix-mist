package com.hermitix.process;

import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * M5 处理队列（R5 事件点，M0 骨架，TASK-004）。
 *
 * <p>职责（01 §11.3 类职责表）：接口 + 内存队列骨架；**实现后置**（M5 里程碑展开）。
 * R5 事件点预留位：缩略图生成/元数据提取/规范校验的入队调用点，M3~M4 上传落库后触发。
 */
public interface ProcessQueue {

    /** 提交一个处理任务（R5 事件点：不阻塞素材入库，失败重试超限标记不阻塞——21 §3.5 降级口径）。 */
    void submit(ProcessTask task);

    /** 队列积压深度（管理端监控输入）。 */
    int pendingCount();

    /** 处理任务（R5 事件点预留：M5 展开为缩略图/元数据/规范校验具体任务）。 */
    interface ProcessTask {
        String eventType();

        void run();
    }

    /** 内存队列骨架（M0）：FIFO + 单线程消费占位；M5 替换为带并发度/重试/持久化的实现。 */
    final class InMemoryProcessQueue implements ProcessQueue {

        private final ConcurrentLinkedQueue<ProcessTask> queue = new ConcurrentLinkedQueue<>();
        private final AtomicBoolean started = new AtomicBoolean(false);

        @Override
        public void submit(ProcessTask task) {
            queue.add(task);
        }

        @Override
        public int pendingCount() {
            return queue.size();
        }

        /** M0 骨架不启动消费循环（实现后置）；此方法仅为生命周期自检保留。 */
        public boolean isStarted() {
            return started.get();
        }
    }

    /** M0 单例位（装配期注入；M5 展开时替换实现，不动调用点——R5 事件点稳定）。 */
    final class Holder {
        private static final ProcessQueue INSTANCE = new InMemoryProcessQueue();

        private Holder() {
        }

        public static ProcessQueue get() {
            return INSTANCE;
        }
    }
}