//! 上传链数据模型（task_id/sha256/size/total_chunks/status/expire_at；19 §4.12；20 §5.3）。
//!
//! 由 `api.rs` 按主题拆出（规则 22：控制单体文件体量——api.rs 一度达 831 行超限）。

use serde::{Deserialize, Serialize};

/// 上传任务 data（task_id/sha256/size/total_chunks/status/expire_at，19 §4.12）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UploadTaskData {
    pub task_id: i64,
    pub sha256: String,
    pub size: i64,
    pub total_chunks: i64,
    pub status: String,
    /// TASK-029：断点续传态（init 返回既有任务时带；新任务无）
    #[serde(default)]
    pub received_chunks: Option<i64>,
    #[serde(default)]
    pub chunk_bitmap_b64: Option<String>,
    /// 服务端 chunkBytes（块边界以此为准）
    #[serde(default)]
    pub chunk_bytes: Option<i64>,
    /// TASK-044：重名提醒数据（同名在用素材——服务端按「同名=新版本」语义下发）
    #[serde(default)]
    pub duplicate: Option<UploadDuplicateInfo>,
}

/// 上传预检响应 data（TASK-045：兼容「常规任务」与「秒传命中」两种形态）。
///
/// <p>秒传命中时服务端**已在预检内落库**（返回 instant + asset_id/version_id，**无 task_id**），
/// 故这些字段全部可选——客户端据 instant 分流，避免重复落版本与解析失败。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UploadInitData {
    /// 常规路径：上传任务句柄
    #[serde(default)]
    pub task_id: Option<i64>,
    /// 常规路径：申报大小
    #[serde(default)]
    pub size: Option<i64>,
    /// 常规路径：总分块数
    #[serde(default)]
    pub total_chunks: Option<i64>,
    /// 常规路径：任务状态
    #[serde(default)]
    pub status: Option<String>,
    /// 常规路径：内容哈希
    #[serde(default)]
    pub sha256: Option<String>,
    /// 断点续传：已收块数
    #[serde(default)]
    pub received_chunks: Option<i64>,
    /// 断点续传：块位图（base64）
    #[serde(default)]
    pub chunk_bitmap_b64: Option<String>,
    /// 服务端 chunkBytes（块边界以此为准）
    #[serde(default)]
    pub chunk_bytes: Option<i64>,
    /// 秒传：服务端已在预检内完成落库
    #[serde(default)]
    pub instant: Option<bool>,
    /// 秒传：落库素材 id
    #[serde(default)]
    pub asset_id: Option<i64>,
    /// 秒传：落库版本 id
    #[serde(default)]
    pub version_id: Option<i64>,
    /// 秒传：blob id
    #[serde(default)]
    pub blob_id: Option<i64>,
    /// 秒传：落库版本号
    #[serde(default)]
    pub version_no: Option<i64>,
    /// 秒传：是否「同名=新版本」语义
    #[serde(default)]
    pub is_new_version: Option<bool>,
    /// TASK-044：重名提醒数据（告知性，不阻断）
    #[serde(default)]
    pub duplicate: Option<UploadDuplicateInfo>,
    /// TASK-045：预检警告档（命名规范等——告知性，可继续）
    #[serde(default)]
    pub warnings: Option<Vec<String>>,
}

/// 上传重名提醒数据（端侧详设 §3.7：告知性，不阻断上传）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UploadDuplicateInfo {
    /// 同名素材 id
    pub asset_id: i64,
    /// 同名素材名
    pub asset_name: String,
    /// 本次将生成的版本号
    pub next_version_no: i64,
}

/// 完成响应 data（asset_id/version_id/blob_id/sha256，20 §5.3 complete）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UploadCompleteData {
    pub asset_id: i64,
    pub version_id: i64,
    #[serde(default)]
    pub blob_id: Option<i64>,
    pub sha256: String,
    /// TASK-044：本次落库版本号（同名上传时为递增后的版本号）
    #[serde(default)]
    pub version_no: Option<i64>,
    /// TASK-044：是否走了「同名=新版本」语义（同名素材追加版本而非新建素材）
    #[serde(default)]
    pub is_new_version: Option<bool>,
}
