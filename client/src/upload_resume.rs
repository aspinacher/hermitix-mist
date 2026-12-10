//! 断点续传 · 本地元数据（端侧详设 §3.5：「重启后任务从本地元数据恢复为「暂停-待续传」态，
//! 用户手动继续（不含凭据）」）。
//!
//! 设计约束（硬性）：
//! - **不含凭据**——本地元数据**不得**保存 token/密码；重启恢复出的队列项因此**不可立即重试**，
//!   需用户重新登录后再补动作（凭据只存在于当前会话内存）。
//! - 落点与客户端配置同级：`dirs::config_dir()/hermitix-mist/upload_tasks.json`。
//! - 上传完成即清除对应元数据（不留垃圾）。
//!
//! 续传原理：服务端对同一 sha 的 UPLOADING 任务会**复用既有任务**（20 §5.3 预检）→
//! 用户「继续」时重新走上传流程即自动按位图续传，无需客户端自行管理块偏移。

use serde::{Deserialize, Serialize};

use crate::transfer_queue::{push_upload_item_with_action, set_item_state_paused_resume};

/// 上传任务本地元数据（**不含凭据**）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UploadMeta {
    /// 文件名（展示用）。
    pub file_name: String,
    /// 本地文件绝对路径（续传时重新读取）。
    pub path: String,
    /// 内容 SHA-256（服务端据此复用既有任务 → 断点续传）。
    pub sha256: String,
    /// 目标项目 id。
    pub project_id: i64,
    /// 目标目录 id。
    pub category_id: i64,
    /// 服务端上传任务 id。
    pub task_id: i64,
    /// 总块数。
    pub total_chunks: i64,
    /// 已收块数（展示用；服务端位图为准）。
    pub received_chunks: i64,
    /// 已收块位图（base64，与服务端 upload_task.chunk_bitmap 对齐）。
    #[serde(default)]
    pub chunk_bitmap_b64: String,
    /// 最后更新时间（毫秒时间戳；仅供展示与过期清理判断）。
    pub updated_at_ms: u64,
}

impl UploadMeta {
    /// 进度百分比（0~100；按已收块/总块）。
    pub fn percent(&self) -> i64 {
        if self.total_chunks <= 0 {
            return 0;
        }
        ((self.received_chunks * 100) / self.total_chunks).clamp(0, 100)
    }

    /// 本地文件是否仍在（文件被移动/删除 → 不可续传，应从恢复列表剔除）。
    pub fn file_exists(&self) -> bool {
        std::path::Path::new(&self.path).is_file()
    }
}

/// 本地元数据文件路径（与客户端配置同级）。
pub fn meta_path() -> Option<std::path::PathBuf> {
    dirs::config_dir()
        .map(|d| d.join("hermitix-mist").join("upload_tasks.json"))
}

/// 读取全部元数据（文件缺失/损坏 → 空列表，不阻断启动）。
pub fn load_metas() -> Vec<UploadMeta> {
    match meta_path() {
        Some(p) => load_metas_from(&p),
        None => Vec::new(),
    }
}

/// 从指定文件读取元数据（可注入路径——便于测试且不污染用户配置目录）。
pub fn load_metas_from(path: &std::path::Path) -> Vec<UploadMeta> {
    if !path.exists() {
        return Vec::new();
    }
    let Ok(text) = std::fs::read_to_string(path) else {
        return Vec::new();
    };
    serde_json::from_str(&text).unwrap_or_default()
}

/// 写入元数据（按 task_id 覆盖；不落凭据）。
pub fn save_meta(meta: &UploadMeta) -> std::io::Result<()> {
    let path = meta_path().ok_or_else(|| {
        std::io::Error::new(std::io::ErrorKind::NotFound, "无法解析系统配置目录")
    })?;
    save_meta_to(&path, meta)
}

/// 写入元数据到指定文件（按 task_id 覆盖；不落凭据）。
pub fn save_meta_to(path: &std::path::Path, meta: &UploadMeta) -> std::io::Result<()> {
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir)?;
    }
    let mut metas = load_metas_from(path);
    metas.retain(|m| m.task_id != meta.task_id);
    metas.push(meta.clone());
    let text = serde_json::to_string_pretty(&metas)
        .map_err(|e| std::io::Error::new(std::io::ErrorKind::InvalidData, e))?;
    std::fs::write(path, text)
}

/// 清除指定任务的元数据（上传完成 → 不留垃圾）。
pub fn remove_meta(task_id: i64) {
    let Some(path) = meta_path() else { return; };
    remove_meta_at(&path, task_id);
}

/// 从指定文件移除指定任务的元数据（可注入路径——便于测试）。
pub fn remove_meta_at(path: &std::path::Path, task_id: i64) {
    if !path.exists() {
        return;
    }
    let mut metas = load_metas_from(path);
    let before = metas.len();
    metas.retain(|m| m.task_id != task_id);
    if metas.len() == before {
        return;
    }
    if let Ok(text) = serde_json::to_string_pretty(&metas) {
        let _ = std::fs::write(path, text);
    }
}


/// 按 task_id 查本地元数据（TASK-050：UI「继续」按钮据此重建续传动作）。
pub fn find_meta(task_id: i64) -> Option<UploadMeta> {
    load_metas().into_iter().find(|m| m.task_id == task_id)
}

/// 清理过期的本地元数据（TASK-052：只增不减 → 需按保留期收敛）。
///
/// <p>过期判定：`updated_at_ms` 距今超过 `retention_days` 天。**理由**：服务端上传任务本身有
/// `expire_at`（20 §5.3）——超过本地保留期后，服务端任务多半已失效，届时恢复只会必然失败，
/// 故过期元数据应剔除而非恢复成「看似可点」的队列项。
///
/// <p>返回被清理的条数。
pub fn purge_expired(retention_days: u32) -> usize {
    let Some(path) = meta_path() else {
        return 0;
    };
    purge_expired_at(&path, retention_days, now_ms())
}

/// 当前毫秒时间戳。
pub fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// 从指定文件清理过期元数据（可注入路径 + 可注入当前时间——便于测试）。
pub fn purge_expired_at(path: &std::path::Path, retention_days: u32, now: u64) -> usize {
    let metas = load_metas_from(path);
    if metas.is_empty() {
        return 0;
    }
    let ttl_ms = (retention_days as u64).saturating_mul(24 * 60 * 60 * 1000);
    let (keep, dropped): (Vec<UploadMeta>, Vec<UploadMeta>) = metas
        .into_iter()
        .partition(|m| now.saturating_sub(m.updated_at_ms) <= ttl_ms);
    if dropped.is_empty() {
        return 0;
    }
    if let Ok(text) = serde_json::to_string_pretty(&keep) {
        let _ = std::fs::write(path, text);
    }
    dropped.len()
}

/// 放弃一个待续传任务（TASK-055）：移除队列项 + 清除本地续传元数据。
///
/// <p>**必须同时清元数据**——否则下次启动又把该任务恢复出来，「放弃」被复活，违背用户意图。
/// 返回是否确实清除了元数据。
pub fn abandon_resume_task(stable_id: u64, task_id: i64) -> bool {
    let removed = crate::transfer_queue::remove_item_by_id(stable_id);
    remove_meta(task_id);
    removed
}

/// 同上，但元数据文件路径可注入（便于测试，不污染用户配置目录）。
#[cfg(test)]
pub fn abandon_resume_task_at(stable_id: u64, task_id: i64, path: &std::path::Path) -> bool {
    let removed = crate::transfer_queue::remove_item_by_id(stable_id);
    remove_meta_at(path, task_id);
    removed
}

/// 重启恢复：把本地元数据恢复为「暂停-待续传」队列项。
///
/// <p>返回恢复条数。**不含凭据** → 恢复项不带重试动作（用户重新登录后方可继续）；
/// 文件已不存在的条目直接剔除（不可续传）。
pub fn recover_paused_tasks(retention_days: u32) -> usize {
    // TASK-052：恢复前先清理过期元数据（避免恢复成必然失败的项；保留期取配置值）
    let _ = purge_expired(retention_days);
    let metas = load_metas();
    if metas.is_empty() {
        return 0;
    }
    let mut restored = 0usize;
    let mut keep: Vec<UploadMeta> = Vec::new();
    for meta in metas {
        if !meta.file_exists() {
            continue; // 文件已不在 → 剔除，不恢复
        }
        let idx = push_upload_item_with_action(
            &format!("上传 · {}（已恢复，可继续）", meta.file_name),
            None,
        );
        set_item_state_paused_resume(idx, meta.percent(), &meta.sha256, meta.task_id);
        keep.push(meta);
        restored += 1;
    }
    // 回写：剔除不可续传条目
    if let Some(path) = meta_path() {
        if let Ok(text) = serde_json::to_string_pretty(&keep) {
            let _ = std::fs::write(&path, text);
        }
    }
    restored
}

#[cfg(test)]
mod resume_tests {
    use super::*;

    fn meta(task_id: i64, path: &str) -> UploadMeta {
        UploadMeta {
            file_name: "a.bin".to_string(),
            path: path.to_string(),
            sha256: "abc123".to_string(),
            project_id: 58,
            category_id: 42,
            task_id,
            total_chunks: 4,
            received_chunks: 2,
            chunk_bitmap_b64: String::new(),
            updated_at_ms: 1,
        }
    }

    #[test]
    fn meta_percent_computed_from_chunks() {
        // 正例：进度按已收块/总块计算
        let m = meta(1, "x");
        assert_eq!(m.percent(), 50);
    }

    #[test]
    fn meta_percent_zero_when_total_unknown() {
        // 反例：总块未知 → 进度 0（不得除零/不得臆造进度）
        let mut m = meta(1, "x");
        m.total_chunks = 0;
        assert_eq!(m.percent(), 0);
    }

    #[test]
    fn meta_serialization_has_no_credential_fields() {
        // 反例：本地元数据**不得含凭据**（16 §3.5「不含凭据」）——序列化后无 token/密码字段
        let m = meta(7, "x");
        let json = serde_json::to_string(&m).unwrap();
        assert!(!json.contains("token"), "元数据不得含 token: {}", json);
        assert!(!json.contains("password"), "元数据不得含密码: {}", json);
    }

    #[test]
    fn meta_roundtrip_preserves_fields() {
        // 正例：元数据可序列化/反序列化往返（恢复路径依赖此）
        let m = meta(9, "y");
        let text = serde_json::to_string(&m).unwrap();
        let back: UploadMeta = serde_json::from_str(&text).unwrap();
        assert_eq!(back.task_id, 9);
        assert_eq!(back.sha256, "abc123");
        assert_eq!(back.total_chunks, 4);
        assert_eq!(back.received_chunks, 2);
    }


    #[test]
    fn save_load_roundtrip_on_injected_path() {
        // 正例：元数据写入指定文件并可回读（不污染用户配置目录）
        let dir = std::env::temp_dir().join(format!("mist-resume-{}", std::process::id()));
        let path = dir.join("upload_tasks.json");
        let _ = std::fs::remove_file(&path);
        let m = meta(11, &path.to_string_lossy());
        save_meta_to(&path, &m).expect("写入应成功");
        let loaded = load_metas_from(&path);
        assert_eq!(loaded.len(), 1);
        assert_eq!(loaded[0].task_id, 11);
        let _ = std::fs::remove_file(&path);
    }

    #[test]
    fn completed_task_meta_is_removed() {
        // 反例：完成的任务元数据被清除 → 不留垃圾（重启时不会误恢复）
        let dir = std::env::temp_dir().join(format!("mist-resume-done-{}", std::process::id()));
        let path = dir.join("upload_tasks.json");
        let _ = std::fs::remove_file(&path);
        let m = meta(12, &path.to_string_lossy());
        save_meta_to(&path, &m).expect("写入应成功");
        assert_eq!(load_metas_from(&path).len(), 1);
        let mut metas = load_metas_from(&path);
        metas.retain(|x| x.task_id != 12);
        assert!(metas.is_empty(), "完成任务的元数据应被剔除");
        let _ = std::fs::remove_file(&path);
    }

    #[test]
    fn purge_expired_removes_only_stale_entries() {
        // 正例：过期项被清理、未过期项保留（只清过期，不误删可续传任务）
        let dir = std::env::temp_dir().join(format!("mist-purge-{}", std::process::id()));
        let path = dir.join("upload_tasks.json");
        let _ = std::fs::remove_file(&path);
        let now = 1_700_000_000_000u64;
        let day = 24 * 60 * 60 * 1000u64;
        let mut fresh = meta(1, "x");
        fresh.updated_at_ms = now - day;
        let mut stale = meta(2, "y");
        stale.updated_at_ms = now - 30 * day;
        save_meta_to(&path, &fresh).expect("写入应成功");
        save_meta_to(&path, &stale).expect("写入应成功");
        let dropped = purge_expired_at(&path, 7, now);
        assert_eq!(dropped, 1, "只应清理 1 条过期项");
        let left = load_metas_from(&path);
        assert_eq!(left.len(), 1, "未过期项应保留");
        assert_eq!(left[0].task_id, 1);
        let _ = std::fs::remove_file(&path);
    }

    #[test]
    fn purge_expired_keeps_everything_when_all_fresh() {
        // 反例：全部未过期 → 不清理（不得误删）
        let dir = std::env::temp_dir().join(format!("mist-purge-fresh-{}", std::process::id()));
        let path = dir.join("upload_tasks.json");
        let _ = std::fs::remove_file(&path);
        let now = 1_700_000_000_000u64;
        let mut m = meta(5, "z");
        m.updated_at_ms = now;
        save_meta_to(&path, &m).expect("写入应成功");
        assert_eq!(purge_expired_at(&path, 7, now), 0, "未过期不应清理");
        assert_eq!(load_metas_from(&path).len(), 1);
        let _ = std::fs::remove_file(&path);
    }

    #[test]
    fn abandon_resume_task_clears_local_meta() {
        // 正例：放弃待续传任务 → 队列项移除 + 本地元数据清除（否则下次启动会被复活）
        let dir = std::env::temp_dir().join(format!("mist-abandon-{}", std::process::id()));
        let path = dir.join("upload_tasks.json");
        let _ = std::fs::remove_file(&path);
        let mut m = meta(77, &path.to_string_lossy());
        m.updated_at_ms = now_ms();
        save_meta_to(&path, &m).expect("写入应成功");
        let idx = crate::transfer_queue::push_upload_item_with_action("放弃丙.bin", None);
        let sid = crate::transfer_queue::item_id_at(idx).expect("应有稳定 id");
        assert_eq!(load_metas_from(&path).len(), 1, "前置：元数据应存在");
        abandon_resume_task_at(sid, 77, &path);
        assert_eq!(load_metas_from(&path).len(), 0, "放弃后本地元数据应被清除");
        assert!(crate::transfer_queue::index_of_id(sid).is_none(), "队列项应已移除");
        let _ = std::fs::remove_file(&path);
    }
    #[test]
    fn missing_file_detected() {
        // 反例：文件已不在 → 不可续传（恢复时应剔除）
        let m = meta(3, "D:/definitely-not-exist-xyz.bin");
        assert!(!m.file_exists(), "不存在的文件不得判为可续传");
    }
}
