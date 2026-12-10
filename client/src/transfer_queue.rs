//! P6 传输队列（端侧详设 §3.5 传输队列；原型 视图 F 底部面板）。
//!
//! 队列项字段（端侧详设 §3.5）：文件名/方向（上/下）/进度条/分块位图指示（已收块可视化）/
//! 速度/状态（排队/传输中/暂停-待续传/失败-重试 n/3/完成）。
//!
//! 本轮实现范围：导出任务入队（服务端已异步化，20 §5.1 GET /api/v1/admin/exports 列表为数据源）
//! + 队列面板（进度条 + 状态 pill + 方向标签 + 图例）。上传方向已接线（客户端工作线程进度回写）；
//! 下载方向与「暂停-待续传」恢复态当前无数据源——已按精确豁免登记（见变体注释），不虚构数据。
//! （上传链路当前为同步调用，无任务态可展示）。
//!
//! 断点续传呈现（§3.5）：进度条分段着色（已确认块 vs 待重传块）——导出为整体任务，
//! 无分块位图，故位图位显示「整体任务」而非伪造分块示意（不虚构数据）。

use crate::admin_api::ExportTaskListData;
use crate::api::ApiClient;
use gtk4::prelude::*;
use gtk4::Orientation;

// TASK-063：传输队列**数据模型**已抽至 `transfer_queue_model`（规则 22 拆分）；此处重导出，
// **既有调用点零改动**。
// 视图快照重导出（`upload_ui` 经 `transfer_queue::local_snapshots` 引用——保持调用点不变）。
pub use crate::transfer_queue_view::local_snapshots;

pub(crate) use crate::transfer_queue_model::{
    next_item_id, now_ms, QueueItem, QueueItemState, RetryAction, TransferDirection,
    DEFAULT_RETRY_LIMIT,
};


/// 本机队列项（上传/下载在客户端工作线程内执行，进度经回调回写）。
///
/// <p>用全局 Mutex 而非 thread_local：进度回调发生在**工作线程**，若队列是
/// thread_local 则工作线程更新不到主线程登记的队列项（进度永远停在 0）。
/// <p>导出项来自服务端（20 §5.1 GET /api/v1/admin/exports）；本机项随进程消失
///（断点续传的本地元数据恢复属 §3.5 后续项）。
pub(crate) static LOCAL_UPLOADS: std::sync::Mutex<Vec<QueueItem>> = std::sync::Mutex::new(Vec::new());

/// 默认重试上限（外置配置的缺省值——工程规范「次数外置」的缺省口径）。

/// 续传前的服务端任务判定结果（TASK-053）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ResumeCheck {
    /// 任务仍为 UPLOADING → 可续传。
    Proceed,
    /// 不可续传（已终结 / 已过期 / 不存在）——附**面向用户的原因**。
    NotResumable(String),
}

/// 判定服务端上传任务是否仍可续传（纯函数，便于正反例测试）。
///
/// <p>真权威是服务端 `upload_task` 的状态与存在性：仅 `UPLOADING` 可续传；
/// 其他状态（COMPLETED 等）表示任务已终结；查询失败（404/4006）表示已过期或不存在。
pub fn classify_resume_task(status: Option<&str>) -> ResumeCheck {
    match status {
        Some("UPLOADING") => ResumeCheck::Proceed,
        Some(other) => ResumeCheck::NotResumable(format!(
            "服务端任务已终结（{}），无需继续；已清除本地续传记录",
            other
        )),
        None => ResumeCheck::NotResumable(
            "服务端任务已过期或不存在，请重新上传；已清除本地续传记录".to_string(),
        ),
    }
}

/// 执行一次重试（后台线程；动作按类型分发；结果回写队列项）。
///
/// <p>失败落终态（原因可见）；成功落完成态。**不静默吞**。
pub fn execute_retry(index: usize) {
    let Some(action) = retry_action(index) else {
        return;
    };
    if !begin_retry(index) {
        return;
    }
    std::thread::spawn(move || {
        let result: Result<String, String> = match &action {
            RetryAction::Upload {
                base,
                token,
                project_id,
                category_id,
                path,
                name,
                resume_task_id,
            } => {
                // TASK-053：服务端二次校验——真权威是服务端 upload_task 的状态/存在性
                //（本地保留期只是本地判据；服务端任务过期后恢复必然失败）。
                // **仅续传场景做此校验**（resume_task_id=Some）；普通失败重试不属同类场景。
                let check: Result<(), String> = (|| {
                    let tid = match resume_task_id {
                        Some(t) => *t,
                        None => return Ok(()),
                    };
                    let client = crate::api::ApiClient::new(base.clone(), 15000)
                        .map_err(|e| format!("连接失败：{}", e))?;
                    let status = client
                        .get_task(token, *project_id, tid)
                        .ok()
                        .map(|t| t.status);
                    match classify_resume_task(status.as_deref()) {
                        ResumeCheck::Proceed => Ok(()),
                        ResumeCheck::NotResumable(reason) => {
                            crate::upload_resume::remove_meta(tid);
                            Err(reason)
                        }
                    }
                })();
                match check {
                    Err(msg) => Err(msg),
                    Ok(()) => match crate::flows::upload_file_flow(
                        base, 15000, token, *project_id, *category_id, path.as_path(), |_p| {}
                    ) {
                        Ok(done) => Ok(format!("{} 已入库（asset {}）", name, done.asset_id)),
                        Err(e) => Err(format!("{}", e)),
                    },
                }
            }
            RetryAction::DownloadBinary {
                base,
                token,
                project_id,
                asset_id,
                name,
                version_no,
            } => {
                let client = crate::api::ApiClient::new(base.clone(), 15000);
                match client {
                    Ok(c) => match c.download_asset_binary(token, *project_id, *asset_id) {
                        Ok(bytes) => match dirs::download_dir() {
                            Some(d) => {
                                let p = d.join(format!("hermitix-{}-v{}.bin", name, version_no));
                                match std::fs::write(&p, &bytes) {
                                    Ok(()) => Ok(format!("{} 字节 → {}", bytes.len(), p.display())),
                                    Err(e) => Err(format!("落盘失败：{}", e)),
                                }
                            }
                            None => Err("无法解析下载目录".to_string()),
                        },
                        Err(e) => Err(format!("{}", e)),
                    },
                    Err(e) => Err(format!("{:#}", e)),
                }
            }
            RetryAction::DownloadBatch {
                base,
                token,
                project_id,
                asset_ids,
            } => {
                let client = crate::api::ApiClient::new(base.clone(), 30000);
                match client {
                    Ok(c) => match c.download_batch_zip_with_progress(token, *project_id, asset_ids, |_, _| {}) {
                        Ok(bytes) => match dirs::download_dir() {
                            Some(d) => {
                                let p = d.join(format!("hermitix-batch-{}.zip", project_id));
                                match std::fs::write(&p, &bytes) {
                                    Ok(()) => Ok(format!("{} 字节 → {}", bytes.len(), p.display())),
                                    Err(e) => Err(format!("落盘失败：{}", e)),
                                }
                            }
                            None => Err("无法解析下载目录".to_string()),
                        },
                        Err(e) => Err(format!("{}", e)),
                    },
                    Err(e) => Err(format!("{:#}", e)),
                }
            }
        };
        match result {
            Ok(detail) => finish_upload_item(index, true, Some(detail)),
            Err(e) => finish_upload_item(index, false, Some(e)),
        }
    });
}

/// 当前毫秒时间戳（客户端自测速率用；TASK-057）。
/// 按稳定 id 查当前索引（移除项后索引会漂移，UI 必须按 id 操作）。
pub fn index_of_id(stable_id: u64) -> Option<usize> {
    LOCAL_UPLOADS
        .lock()
        .unwrap()
        .iter()
        .position(|item| item.stable_id == stable_id)
}

/// 放弃（移除）指定队列项（TASK-054：让失败/作废项可被清退）。
///
/// <p>按**稳定 id**定位 → 移除后其它项的索引变化不影响它们（UI 全部按 id 操作）。
/// 返回是否确实移除。
pub fn remove_item_by_id(stable_id: u64) -> bool {
    let mut q = LOCAL_UPLOADS.lock().unwrap();
    let before = q.len();
    q.retain(|item| item.stable_id != stable_id);
    q.len() != before
}

/// 取指定项的稳定 id（按当前索引；供 UI 登记时记录）。
pub fn item_id_at(index: usize) -> Option<u64> {
    LOCAL_UPLOADS.lock().unwrap().get(index).map(|i| i.stable_id)
}

/// 失败队列项是否还可重试（未超上限且有可重试动作）。
pub fn can_retry(index: usize) -> bool {
    LOCAL_UPLOADS.lock().unwrap().get(index).map_or(false, |item| {
        item.retry_count < item.retry_limit && item.action.is_some()
    })
}

/// 取队列项的可重试动作（供面板「重试/继续」按钮使用）。
pub fn retry_action(index: usize) -> Option<RetryAction> {
    LOCAL_UPLOADS.lock().unwrap().get(index).and_then(|i| i.action.clone())
}

/// 重试一次（计数 +1；状态回到传输中；超限则拒绝——不无限重试）。
pub fn begin_retry(index: usize) -> bool {
    let mut q = LOCAL_UPLOADS.lock().unwrap();
    let Some(item) = q.get_mut(index) else {
        return false;
    };
    if item.retry_count >= item.retry_limit || item.action.is_none() {
        return false;
    }
    item.retry_count += 1;
    item.state = QueueItemState::Running;
    item.progress = 0;
    item.note = Some(format!("重试 {}/{}", item.retry_count, item.retry_limit));
    item.error = None;
    true
}

/// 转手动（失败超限或用户主动转手动 → 暂停-待续传态；用户可手动继续）。
pub fn to_manual(index: usize) -> bool {
    let mut q = LOCAL_UPLOADS.lock().unwrap();
    let Some(item) = q.get_mut(index) else {
        return false;
    };
    item.state = QueueItemState::PausedResume;
    item.note = Some("已转手动（待续传）".to_string());
    true
}

/// 登记上传队列项并记录文件总大小（TASK-057：速率估算需要总大小）。
pub fn push_upload_item_with_action_and_size(
    name: &str,
    action: Option<RetryAction>,
    total_bytes: u64,
) -> usize {
    let idx = push_upload_item_with_action(name, action);
    let mut q = LOCAL_UPLOADS.lock().unwrap();
    if let Some(item) = q.get_mut(idx) {
        item.total_bytes = Some(total_bytes);
        item.started_at_ms = now_ms();
    }
    idx
}

/// 登记一个可重试的上传队列项（带重试动作）。
pub fn push_upload_item_with_action(name: &str, action: Option<RetryAction>) -> usize {
    let mut q = LOCAL_UPLOADS.lock().unwrap();
    q.push(QueueItem {
            stable_id: next_item_id(),
            bitmap_b64: None,
            received_chunks: None,
            total_chunks: None,
            total_bytes: None,
            started_at_ms: now_ms(),
            speed_bps: None,
        direction: TransferDirection::Upload,
        name: name.to_string(),
        progress: 0,
        state: QueueItemState::Running,
        note: Some("传输中".to_string()),
        detail: None,
        error: None,
        retry_count: 0,
        retry_limit: DEFAULT_RETRY_LIMIT,
        action,
        resume_task_id: None,
    });
    q.len() - 1
}

/// 把队列项置为「暂停-待续传」（TASK-049：重启后从本地元数据恢复）。
///
/// <p>恢复项**不带重试动作**——本地元数据不含凭据（16 §3.5「不含凭据」），
/// 用户重新登录后方可继续。
pub fn set_item_state_paused_resume(index: usize, percent: i64, sha: &str, task_id: i64) {
    let mut q = LOCAL_UPLOADS.lock().unwrap();
    if let Some(item) = q.get_mut(index) {
        item.state = QueueItemState::PausedResume;
        item.resume_task_id = Some(task_id);
        item.progress = percent.clamp(0, 100);
        item.note = Some(format!("暂停-待续传（{}）· sha {}", item.progress, &sha[..sha.len().min(12)]));
        item.detail = Some("重启后由本地元数据恢复；重新登录后可继续".to_string());
    }
}

/// 列出待续传（恢复）队列项：(队列索引, task_id, 展示名, 进度)。
///
/// <p>供 UI 渲染「继续」按钮（TASK-050）——恢复项初始**不带动作**（不含凭据），
/// 用户登录后由 UI 调 [`set_item_action`] 补上当前会话凭据。
pub fn resumable_items() -> Vec<(usize, i64, String, i64)> {
    let q = LOCAL_UPLOADS.lock().unwrap();
    q.iter()
        .enumerate()
        .filter_map(|(i, item)| {
            let task_id = item.resume_task_id?;
            Some((i, task_id, item.name.clone(), item.progress))
        })
        .collect()
}

/// 给队列项补上可执行动作（TASK-050：恢复项登录后补当前会话凭据 → 可继续）。
pub fn set_item_action(index: usize, action: Option<RetryAction>) {
    let mut q = LOCAL_UPLOADS.lock().unwrap();
    if let Some(item) = q.get_mut(index) {
        item.action = action;
        if item.state == QueueItemState::PausedResume {
            item.note = Some("已就绪（可继续）".to_string());
        }
    }
}

/// 更新上传队列项的分块位图（TASK-056：已收块可视化——设计明文要求「分块位图指示」）。
///
/// <p>位图为服务端回显（base64；每 bit = 1 块，与 upload_task.chunk_bitmap 对齐）。
pub fn update_upload_bitmap(index: usize, bitmap_b64: &str, received: i64, total: i64) {
    let mut q = LOCAL_UPLOADS.lock().unwrap();
    if let Some(item) = q.get_mut(index) {
        item.bitmap_b64 = Some(bitmap_b64.to_string());
        item.received_chunks = Some(received);
        item.total_chunks = Some(total);
    }
}

/// 更新上传队列项进度（0~100）。
pub fn update_upload_progress(index: usize, percent: i64) {
    update_upload_progress_at(index, percent, now_ms())
}

/// 更新上传进度并估算平均速率（TASK-057；可注入当前时间——便于测试）。
///
/// <p>速率口径：**估算平均速率** =（进度% × 总大小）÷ 已耗时。服务端 upload_task 不返回速率
/// （全仓 grep 零命中），故为客户端自测估算值，UI 文案须标注「均速（估算）」。
pub fn update_upload_progress_at(index: usize, percent: i64, now_ms: u64) {
    let mut q = LOCAL_UPLOADS.lock().unwrap();
    let Some(item) = q.get_mut(index) else {
        return;
    };
    item.progress = percent;
    if let Some(total) = item.total_bytes {
        let elapsed_ms = now_ms.saturating_sub(item.started_at_ms);
        if elapsed_ms >= 1000 && total > 0 {
            let done_bytes = (total as u128 * percent.max(0).min(100) as u128 / 100) as u64;
            item.speed_bps = Some(done_bytes * 1000 / elapsed_ms);
        }
    }
}

/// 完成队列项（成功/失败均落终态——失败原因可见）。
pub fn finish_upload_item(index: usize, ok: bool, detail: Option<String>) {
    let mut q = LOCAL_UPLOADS.lock().unwrap();
    if let Some(item) = q.get_mut(index) {
        if ok {
            item.progress = 100;
            item.state = QueueItemState::Done;
            item.note = Some("已完成".to_string());
        } else {
            item.state = QueueItemState::Failed;
            item.note = Some("失败".to_string());
        }
        item.detail = detail;
    }
}

/// 登记一个可重试的下载队列项（带重试动作）。
pub fn push_download_item_with_action(name: &str, action: Option<RetryAction>) -> usize {
    let mut q = LOCAL_UPLOADS.lock().unwrap();
    q.push(QueueItem {
            stable_id: next_item_id(),
            bitmap_b64: None,
            received_chunks: None,
            total_chunks: None,
            total_bytes: None,
            started_at_ms: now_ms(),
            speed_bps: None,
        direction: TransferDirection::Download,
        name: name.to_string(),
        progress: 0,
        state: QueueItemState::Running,
        note: Some("接收中".to_string()),
        detail: None,
        error: None,
        retry_count: 0,
        retry_limit: DEFAULT_RETRY_LIMIT,
        action,
        resume_task_id: None,
    });
    q.len() - 1
}

/// 更新下载队列项进度（已收/总量；总量未知时保持 0）。
pub fn update_download_progress(index: usize, received: u64, total: u64) {
    let mut q = LOCAL_UPLOADS.lock().unwrap();
    if let Some(item) = q.get_mut(index) {
        let percent = if total > 0 {
            ((received as f64 / total as f64) * 100.0).round() as i64
        } else {
            0
        };
        item.progress = percent.clamp(0, 99);
        item.note = Some(format!("接收中 {}%", item.progress));
    }
}

/// 快照本地上传队列项。
fn local_upload_items() -> Vec<QueueItem> {
    LOCAL_UPLOADS.lock().unwrap().clone()
}

/// P6 传输队列面板（视图 F 底部面板）。
#[derive(Clone)]
pub struct TransferQueuePanel {
    /// 面板根容器。
    pub root: gtk4::Box,
    /// 队列项容器。
    pub items_col: gtk4::Box,
    /// 状态行（最近一次刷新结果）。
    pub status: gtk4::Label,
    /// 刷新按钮（点击重新拉取任务列表）。
    pub refresh_btn: gtk4::Button,
}

/// 构建传输队列面板。
pub fn build_transfer_queue_panel() -> TransferQueuePanel {
    let root = gtk4::Box::new(Orientation::Vertical, 8);
    root.set_margin_top(12);
    root.set_margin_bottom(12);
    root.set_margin_start(16);
    root.set_margin_end(16);

    let title = gtk4::Label::new(Some("传输任务 · 断点续传位图 · 重试上限 3 次"));
    title.add_css_class("title-2");
    title.set_halign(gtk4::Align::Start);
    root.append(&title);

    let refresh_btn = gtk4::Button::with_label("刷新队列");
    refresh_btn.set_halign(gtk4::Align::Start);
    root.append(&refresh_btn);

    let items_col = gtk4::Box::new(Orientation::Vertical, 6);
    root.append(&items_col);

    let status = gtk4::Label::new(Some("队列为空"));
    status.set_halign(gtk4::Align::Start);
    root.append(&status);

    // 图例（原型视图 F：已确认块 / 失败块 / 待重传块）
    let legend = gtk4::Label::new(Some(
        "图例：已完成段 = 已确认 · 失败段 = 失败 · 未完成段 = 待处理 · 重启后任务恢复为「暂停-待续传」态（用户手动继续，不含凭据）",
    ));
    legend.set_halign(gtk4::Align::Start);
    root.append(&legend);

    TransferQueuePanel {
        root,
        items_col,
        status,
        refresh_btn,
    }
}

/// 拉取导出任务并渲染队列（数据源：20 §5.1 GET /api/v1/admin/exports）。
pub fn refresh_queue(client: &ApiClient, token: &str, project_id: i64, panel: &TransferQueuePanel) {
    match list_export_tasks(client, token, project_id) {
        Ok(items) => {
            // 队列 = 本地上传项 + 服务端导出项（视图 F 底部面板承载多方向任务）
            let export_count = items.len();
            let mut all = local_upload_items();
            all.extend(items);
            let upload_count = all.len() - export_count;
            render_items(&all, &panel.items_col);
            panel.status.set_text(&format!(
                "共 {} 项（上传 {} + 导出 {}）",
                all.len(),
                upload_count,
                export_count
            ));
        }
        Err(e) => {
            // 服务端列表失败时，本地上传项仍可展示（降级不丢本机任务）
            let local = local_upload_items();
            if !local.is_empty() {
                render_items(&local, &panel.items_col);
                panel.status.set_text(&format!(
                    "导出任务刷新失败：{}（本地上传 {} 项仍在队列）",
                    e,
                    local.len()
                ));
            } else {
                panel.status.set_text(&format!("队列刷新失败：{}", e));
            }
        }
    }
}

/// 拉取导出任务列表（API 层；失败显式返回错误码）。
fn list_export_tasks(
    client: &ApiClient,
    token: &str,
    project_id: i64,
) -> Result<Vec<QueueItem>, String> {
    let data: ExportTaskListData = client
        .list_export_tasks(token, project_id, 1, 50)
        .map_err(|e| format!("{}", e))?;
    Ok(data.list.iter().map(QueueItem::from_export).collect())
}

/// 渲染队列项（方向 + 名称 + 状态 pill + 进度条 + 详情行）。
fn render_items(items: &[QueueItem], col: &gtk4::Box) {
    while let Some(child) = col.first_child() {
        col.remove(&child);
    }
    if items.is_empty() {
        let l = gtk4::Label::new(Some("（队列为空）"));
        l.set_halign(gtk4::Align::Start);
        col.append(&l);
        return;
    }
    for (item_index, item) in items.iter().enumerate() {
        let row = gtk4::Box::new(Orientation::Vertical, 4);

        let head = gtk4::Box::new(Orientation::Horizontal, 8);
        let dir = gtk4::Label::new(Some(item.direction.label()));
        dir.set_halign(gtk4::Align::Start);
        head.append(&dir);
        let name = gtk4::Label::new(Some(&item.name));
        name.set_halign(gtk4::Align::Start);
        head.append(&name);
        let state_label = item.state.label(0);
        let state = gtk4::Label::new(Some(&state_label));
        head.append(&state);
        row.append(&head);

        // 进度条（已完成段着色；导出为整体任务故单段）
        let bar = gtk4::ProgressBar::new();
        bar.set_fraction((item.progress.clamp(0, 100) as f64) / 100.0);
        bar.set_show_text(true);
        bar.set_text(Some(&format!("{}%", item.progress)));
        row.append(&bar);

        let mut detail = String::new();
        if let Some(n) = item.note.as_ref() {
            detail.push_str(n);
        }
        if let Some(d) = item.detail.as_ref() {
            if !detail.is_empty() {
                detail.push_str(" · ");
            }
            detail.push_str(d);
        }
        if let Some(e) = item.error.as_ref() {
            if !detail.is_empty() {
                detail.push_str(" · ");
            }
            detail.push_str(e);
        }
        let detail_label = gtk4::Label::new(Some(&detail));
        detail_label.set_halign(gtk4::Align::Start);
        row.append(&detail_label);

        // 失败/暂停项：重试（未超上限）与转手动按钮（端侧详设 §3.5 状态集「失败-重试 n/3」）
        let idx = item_index;
        let ops = gtk4::Box::new(Orientation::Horizontal, 6);
        if item.state == QueueItemState::Failed || item.state == QueueItemState::PausedResume {
            let btn_retry = gtk4::Button::with_label("重试");
            let can = can_retry(idx);
            btn_retry.set_sensitive(can);
            let col_retry = col.clone();
            btn_retry.connect_clicked(move |_| {
                // 真实执行重试（后台线程跑动作；结果回写队列项）
                execute_retry(idx);
                let _ = &col_retry;
            });
            ops.append(&btn_retry);

            let btn_manual = gtk4::Button::with_label("转手动");
            let col_manual = col.clone();
            btn_manual.connect_clicked(move |_| {
                to_manual(idx);
                col_manual.set_tooltip_text(Some("已转手动（待续传）"));
            });
            ops.append(&btn_manual);
        }
        row.append(&ops);

        col.append(&row);
    }
}

#[cfg(test)]
mod transfer_queue_tests;




