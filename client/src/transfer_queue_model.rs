//! 传输队列**数据模型**（端侧详设 §3.5 队列项字段/状态集；原型 视图 F）。
//!
//! 由 `transfer_queue.rs` 按主题拆出（TASK-063；规则 22：代码文件 ≤800 行——
//! `transfer_queue.rs` 一度达 782 行，为客户端最大文件）。
//!
//! 本模块只放**纯数据**（方向/状态/队列项/重试动作/稳定 id 分配/时间戳）；
//! 队列的读写操作与 UI 渲染仍在 `transfer_queue.rs`。`transfer_queue.rs` 以 `pub use`
//! 重导出全部公共项 → **既有调用点零改动**。

use crate::admin_api::ExportTaskData;

/// 队列项方向（端侧详设 §3.5「方向（上/下）」）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TransferDirection {
    /// 上传（客户端 → 服务端）。
    Upload,
    /// 下载（服务端 → 客户端）。
    ///
    /// <p>数据源：客户端素材下载/批量 zip 下载动作（TASK-041 接线）。
    Download,
    /// 导出（服务端生成产物 → 客户端取回；M6 复用下载队列体验）。
    Export,
}

impl TransferDirection {
    /// 展示标签（原型视图 F 的方向标签）。
    pub fn label(self) -> &'static str {
        match self {
            TransferDirection::Upload => "↑ 上传",
            TransferDirection::Download => "↓ 下载",
            TransferDirection::Export => "↓ 导出",
        }
    }
}

/// 队列项状态（端侧详设 §3.5：排队/传输中/暂停-待续传/失败-重试 n/3/完成）。
#[derive(Debug, Clone, PartialEq, Eq, Copy)]
pub enum QueueItemState {
    /// 排队中（已入队未开始）。
    Queued,
    /// 传输中。
    Running,
    /// 暂停-待续传（重启后从本地元数据恢复；用户手动继续）。
    ///
    /// <p>数据源：失败任务「转手动」后进入此态（用户手动继续，含凭据）——
    /// 端侧详设 §3.5「暂停-待续传」。
    PausedResume,
    /// 失败（可重试，重试上限 3 次转手动）。
    Failed,
    /// 已完成。
    Done,
}

impl QueueItemState {
    /// 状态展示文案。
    pub fn label(&self, retry: i32) -> String {
        match self {
            QueueItemState::Queued => "排队中".to_string(),
            QueueItemState::Running => "传输中".to_string(),
            QueueItemState::PausedResume => "暂停-待续传".to_string(),
            QueueItemState::Failed => format!("失败 · 重试 {}/3", retry),
            QueueItemState::Done => "已完成".to_string(),
        }
    }
}

/// 队列项（一条传输任务）。
#[derive(Debug, Clone)]
pub struct QueueItem {
    /// 稳定项 id（TASK-054：队列项可被移除 → 索引会漂移，故 UI 全部按 id 操作）。
    pub stable_id: u64,
    /// 分块位图（base64；每 bit = 1 块，TASK-056：端侧详设 §3.5「分块位图指示（已收块可视化）」）。
    pub bitmap_b64: Option<String>,
    /// 已收块数（位图已确认块计数）。
    pub received_chunks: Option<i64>,
    /// 总块数。
    pub total_chunks: Option<i64>,
    /// 文件总字节数（上传项已知；用于按进度估算已传字节——TASK-057 速率估算口径）。
    pub total_bytes: Option<u64>,
    /// 上传开始时刻（毫秒时间戳；客户端自测速率用）。
    pub started_at_ms: u64,
    /// 客户端自测的**估算平均速率**（字节/秒；TASK-057）。
    ///
    /// <p>口径：由「进度% × 总大小 ÷ 已耗时」估算——**不是服务端权威值**（服务端 upload_task
    /// 不返回速率字段，全仓 grep 零命中），故 UI 文案标注为「均速（估算）」。
    pub speed_bps: Option<u64>,
    /// 方向。
    pub direction: TransferDirection,
    /// 展示名（导出任务为「视图-任务号」）。
    pub name: String,
    /// 进度百分比（0~100）。
    pub progress: i64,
    /// 状态。
    pub state: QueueItemState,
    /// 阶段说明（如 读取中/写出中）。
    pub note: Option<String>,
    /// 已完成行数（导出视图有行数；上传/下载无）。
    pub detail: Option<String>,
    /// 失败原因。
    pub error: Option<String>,
    /// 已重试次数（端侧详设 §3.5 状态集「失败-重试 n/3」）。
    pub retry_count: i32,
    /// 重试上限（外置配置——工程规范「处理失败重试（次数外置）」）。
    pub retry_limit: i32,
    /// 可重试动作（失败后可重试/转手动；None=不可重试）。
    pub action: Option<RetryAction>,
    /// 恢复项标记（TASK-050：重启后由本地元数据恢复的待续传任务 task_id；None=非恢复项）。
    pub resume_task_id: Option<i64>,
}

/// 可重试动作（队列项失败后用于「重试」或「转手动后继续」）。
#[derive(Debug, Clone)]
pub enum RetryAction {
    /// 上传（客户端 → 服务端）：本地文件路径 + 项目。
    Upload {
        base: String,
        token: String,
        project_id: i64,
        /// 目标目录 id（续传必须回原目录——TASK-050 修正原先硬编码 0 的错位）。
        category_id: i64,
        path: std::path::PathBuf,
        name: String,
        /// TASK-053：续传场景的服务端任务 id（Some=恢复项续传，需服务端二次校验）；
        /// None=普通失败重试（非续传场景，不做该校验——同构判据）。
        resume_task_id: Option<i64>,
    },
    /// 单文件下载（当前版本内容流）。
    DownloadBinary {
        base: String,
        token: String,
        project_id: i64,
        asset_id: i64,
        name: String,
        version_no: i64,
    },
    /// 批量 zip 下载。
    DownloadBatch {
        base: String,
        token: String,
        project_id: i64,
        asset_ids: Vec<i64>,
    },
}

impl QueueItem {
    /// 由导出任务构造队列项（服务端状态 → 队列状态映射）。
    pub fn from_export(task: &ExportTaskData) -> Self {
        let state = match task.status.as_str() {
            "RUNNING" => QueueItemState::Running,
            "DONE" => QueueItemState::Done,
            "FAILED" => QueueItemState::Failed,
            _ => QueueItemState::Queued,
        };
        QueueItem {
            stable_id: next_item_id(),
            bitmap_b64: None,
            received_chunks: None,
            total_chunks: None,
            total_bytes: None,
            started_at_ms: now_ms(),
            speed_bps: None,
            direction: TransferDirection::Export,
            name: format!("导出 · {} · 任务 #{}", task.view_type, task.task_id),
            progress: task.progress,
            state,
            note: task.progress_note.clone(),
            detail: Some(format!("{} 行", task.row_count)),
            error: task.error_msg.clone(),
            retry_count: 0,
            retry_limit: DEFAULT_RETRY_LIMIT,
            // 导出任务的重试由服务端队列承担——客户端不重复发起（避免双写产物）
            action: None,
        resume_task_id: None,
        }
    }
}
/// 队列项稳定 id 分配器（单调递增；移除项不影响其它项的 id）。
static NEXT_ITEM_ID: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);

/// 分配一个新的稳定项 id。
pub(crate) fn next_item_id() -> u64 {
    NEXT_ITEM_ID.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
}



pub const DEFAULT_RETRY_LIMIT: i32 = 3;
pub fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

