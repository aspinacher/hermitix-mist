//! 传输队列 · 视图快照（TASK-051：UI 队列行按状态渲染「重试/转手动/继续」并定时刷新）。
//!
//! 由 `transfer_queue.rs` 按主题拆出（规则 22：控制单体文件体量——transfer_queue.rs 一度 861 行超限）。

use crate::transfer_queue::{QueueItemState, TransferDirection, LOCAL_UPLOADS};

/// 本机队列项快照（UI 渲染与刷新用；不含凭据内容）。
#[derive(Debug, Clone)]
pub struct QueueItemSnapshot {
    /// 稳定项 id（TASK-054：UI 操作按此定位）。
    pub stable_id: u64,
    /// 方向。
    pub direction: TransferDirection,
    /// 展示名。
    pub name: String,
    /// 状态。
    pub state: QueueItemState,
    /// 进度（0~100）。
    pub progress: i64,
    /// 阶段说明。
    pub note: Option<String>,
    /// 详情。
    pub detail: Option<String>,
    /// 已重试次数。
    pub retry_count: i32,
    /// 是否可重试（有动作且未超限）。
    pub can_retry: bool,
    /// 是否为重启恢复项。
    pub is_resumable: bool,
    /// 分块位图（base64；每 bit = 1 块）。
    pub bitmap_b64: Option<String>,
    /// 已收块数。
    pub received_chunks: Option<i64>,
    /// 总块数。
    pub total_chunks: Option<i64>,
    /// 客户端自测的估算平均速率（字节/秒；TASK-057）。
    pub speed_bps: Option<u64>,
}

/// 本机队列项快照列表（TASK-051：UI 队列行按状态渲染「重试/转手动/继续」并定时刷新）。
pub fn local_snapshots() -> Vec<QueueItemSnapshot> {
    let q = LOCAL_UPLOADS.lock().unwrap();
    q.iter()
        .enumerate()
        .map(|(_index, item)| QueueItemSnapshot {
            stable_id: item.stable_id,
            direction: item.direction.clone(),
            name: item.name.clone(),
            state: item.state,
            progress: item.progress,
            note: item.note.clone(),
            detail: item.detail.clone(),
            retry_count: item.retry_count,
            can_retry: item.action.is_some() && item.retry_count < item.retry_limit,
            is_resumable: item.resume_task_id.is_some(),
            bitmap_b64: item.bitmap_b64.clone(),
            received_chunks: item.received_chunks,
            total_chunks: item.total_chunks,
            speed_bps: item.speed_bps,
        })
        .collect()
}
