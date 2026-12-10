//! 传输队列测试（TASK-051：由 `transfer_queue.rs` 拆出——规则 22 代码文件 ≤800 行）。
//!
//! 子模块可见父模块私有项（`use super::*`），故测试可直接构造内部队列项。

use super::*;
use crate::admin_api::ExportTaskData;

fn export_task(status: &str, progress: i64) -> ExportTaskData {
    ExportTaskData {
        task_id: 7,
        project_id: Some(1),
        view_type: "ASSETS".to_string(),
        status: status.to_string(),
        row_count: 3,
        progress,
        progress_note: Some("写出中".to_string()),
        file_path: Some("/tmp/x.csv".to_string()),
        error_msg: None,
        created_at: None,
        finished_at: None,
    }
}





#[test]
fn speed_estimated_from_progress_and_size() {
    // 正例：已知总大小 + 足够耗时 → 估算均速（客户端自测口径）
    let idx = push_upload_item_with_action_and_size("速率甲.bin", None, 10 * 1024 * 1024);
    update_upload_progress_at(idx, 50, now_ms() + 2_000);
    let snaps = local_snapshots();
    let s = snaps.iter().find(|s| s.stable_id == item_id_at(idx).unwrap()).expect("应有快照");
    assert!(s.speed_bps.is_some(), "已知大小且耗时足够时应给出估算均速");
}

#[test]
fn speed_absent_without_size_known() {
    // 反例：未知总大小 → 不得臆造速率（保持 None）
    let idx = push_upload_item_with_action("速率乙.bin", None);
    update_upload_progress_at(idx, 50, now_ms() + 2_000);
    let snaps = local_snapshots();
    let s = snaps.iter().find(|s| s.stable_id == item_id_at(idx).unwrap()).expect("应有快照");
    assert!(s.speed_bps.is_none(), "未知总大小时不得臆造速率");
}

#[test]
fn speed_absent_when_elapsed_below_one_second() {
    // 反例：耗时不足 1 秒 → 不出速率（避免除零与瞬时噪声）
    let idx = push_upload_item_with_action_and_size("速率丙.bin", None, 10 * 1024 * 1024);
    update_upload_progress_at(idx, 50, now_ms() + 100);
    let snaps = local_snapshots();
    let s = snaps.iter().find(|s| s.stable_id == item_id_at(idx).unwrap()).expect("应有快照");
    assert!(s.speed_bps.is_none(), "耗时不足 1 秒时不得给出速率");
    assert_eq!(s.progress, 50, "进度本身仍应被更新");
}

#[test]
fn update_upload_bitmap_records_chunk_state() {
    // 正例：位图更新被记入队列项并出现在快照（设计明文「分块位图指示（已收块可视化）」的真实数据源）
    let idx = push_upload_item_with_action("位图甲.bin", None);
    update_upload_bitmap(idx, "AQ==", 1, 8);
    let snaps = local_snapshots();
    let s = snaps.iter().find(|s| s.stable_id == item_id_at(idx).unwrap()).expect("应有快照");
    assert_eq!(s.bitmap_b64.as_deref(), Some("AQ=="));
    assert_eq!(s.received_chunks, Some(1));
    assert_eq!(s.total_chunks, Some(8));
}

#[test]
fn update_upload_bitmap_without_data_keeps_none() {
    // 反例：未拿到位图时不得臆造进度（保持 None）
    let idx = push_upload_item_with_action("位图乙.bin", None);
    let snaps = local_snapshots();
    let s = snaps.iter().find(|s| s.stable_id == item_id_at(idx).unwrap()).expect("应有快照");
    assert!(s.bitmap_b64.is_none(), "无位图数据时不得填造");
    assert!(s.received_chunks.is_none(), "无位图数据时不得填造块数");
}

#[test]
fn remove_item_by_id_keeps_other_items_addressable() {
    // 正例：放弃某项后，其它项**仍可按稳定 id 定位**（索引会漂移 → 必须按 id 操作）
    let a = push_upload_item_with_action("放弃甲.bin", None);
    let b = push_upload_item_with_action("保留乙.bin", None);
    let id_a = item_id_at(a).expect("应有稳定 id");
    let id_b = item_id_at(b).expect("应有稳定 id");
    assert_ne!(id_a, id_b, "稳定 id 必须互不相同");
    assert!(remove_item_by_id(id_a), "应确实移除目标项");
    assert!(index_of_id(id_a).is_none(), "被移除项不应再可定位");
    assert!(index_of_id(id_b).is_some(), "其它项仍应可定位（不受索引漂移影响）");
}

#[test]
fn remove_item_by_id_returns_false_for_unknown_id() {
    // 反例：移除不存在的 id → 返回 false（不得误删其它项）
    let a = push_upload_item_with_action("保留丙.bin", None);
    let id_a = item_id_at(a).expect("应有稳定 id");
    assert!(!remove_item_by_id(id_a + 999_999), "未知 id 不应报告移除成功");
    assert!(index_of_id(id_a).is_some(), "目标项不应被误删");
}

#[test]
fn classify_resume_task_allows_uploading() {
    // 正例：任务仍为 UPLOADING → 可续传
    assert_eq!(classify_resume_task(Some("UPLOADING")), ResumeCheck::Proceed);
}

#[test]
fn classify_resume_task_rejects_finished_task_with_reason() {
    // 反例：任务已终结 → 不可续传，且原因面向用户（说明状态）
    match classify_resume_task(Some("COMPLETED")) {
        ResumeCheck::NotResumable(reason) => {
            assert!(reason.contains("COMPLETED"), "原因应含实际状态: {}", reason);
            assert!(reason.contains("已清除本地续传记录"), "原因应说明已清记录: {}", reason);
        }
        other => panic!("应判定为不可续传，实际 {:?}", other),
    }
}

#[test]
fn classify_resume_task_rejects_missing_task() {
    // 反例：任务不存在/已过期（查询失败）→ 不可续传，提示重新上传
    match classify_resume_task(None) {
        ResumeCheck::NotResumable(reason) => {
            assert!(reason.contains("已过期或不存在"), "原因应指明过期/不存在: {}", reason);
            assert!(reason.contains("重新上传"), "原因应给出下一步: {}", reason);
        }
        other => panic!("应判定为不可续传，实际 {:?}", other),
    }
}

#[test]
fn export_task_maps_to_queue_states() {
    // 正例：RUNNING → 传输中；DONE → 已完成；FAILED → 失败
    let running = QueueItem::from_export(&export_task("RUNNING", 40));
    assert_eq!(running.state, QueueItemState::Running);
    assert_eq!(running.progress, 40);
    assert_eq!(running.direction, TransferDirection::Export);
    let done = QueueItem::from_export(&export_task("DONE", 100));
    assert_eq!(done.state, QueueItemState::Done);
    let failed = QueueItem::from_export(&export_task("FAILED", 10));
    assert_eq!(failed.state, QueueItemState::Failed);
    // 反例边界：未知状态归为排队（不臆造新状态）
    let unknown = QueueItem::from_export(&export_task("WEIRD", 0));
    assert_eq!(unknown.state, QueueItemState::Queued);
}

#[test]
fn state_labels_follow_spec() {
    // 端侧详设 §3.5 状态集：排队/传输中/暂停-待续传/失败-重试 n/3/完成
    assert_eq!(QueueItemState::Queued.label(0), "排队中");
    assert_eq!(QueueItemState::Running.label(0), "传输中");
    assert_eq!(QueueItemState::PausedResume.label(0), "暂停-待续传");
    assert_eq!(QueueItemState::Failed.label(2), "失败 · 重试 2/3");
    assert_eq!(QueueItemState::Done.label(0), "已完成");
}

#[test]
fn local_upload_queue_lifecycle() {
    // 正例：登记 → 进度回写 → 完成（进度 100 + 终态）
    let idx = push_upload_item_with_action("测试甲.bin", None);
    update_upload_progress(idx, 45);
    let snap = local_upload_items();
    let item = snap.last().expect("队列项已登记");
    assert_eq!(item.direction, TransferDirection::Upload);
    assert_eq!(item.progress, 45);
    assert_eq!(item.state, QueueItemState::Running);
    finish_upload_item(idx, true, Some("asset 1".to_string()));
    let snap2 = local_upload_items();
    let item2 = snap2.last().expect("队列项仍在");
    assert_eq!(item2.state, QueueItemState::Done);
    assert_eq!(item2.progress, 100);
}

#[test]
fn download_queue_item_lifecycle() {
    // 正例：登记下载项 → 进度回写 → 完成（方向为下载，进度按已收/总量换算）
    let idx = push_download_item_with_action("素材甲.bin", None);
    let snap = local_upload_items();
    let item = snap.last().expect("队列项已登记");
    assert_eq!(item.direction, TransferDirection::Download);
    assert_eq!(item.state, QueueItemState::Running);
    update_download_progress(idx, 50, 100);
    let snap2 = local_upload_items();
    let item2 = snap2.last().expect("队列项仍在");
    assert_eq!(item2.progress, 50, "50/100 → 50%");
    finish_upload_item(idx, true, Some("200 字节".to_string()));
    let snap3 = local_upload_items();
    let item3 = snap3.last().expect("队列项仍在");
    assert_eq!(item3.state, QueueItemState::Done);
    assert_eq!(item3.progress, 100);
}

/// 造一个带重试动作的失败队列项（上传动作，参数不实际执行）。
fn failed_retryable_item() -> usize {
    let idx = push_upload_item_with_action(
        "重试甲.bin",
        Some(RetryAction::Upload {
            base: "http://127.0.0.1:1".into(),
            token: "t".into(),
            project_id: 1,
            category_id: 0,
            path: std::path::PathBuf::from("nonexistent.bin"),
            name: "重试甲.bin".into(),
                resume_task_id: None,
        }),
    );
    finish_upload_item(idx, false, Some("网络中断".to_string()));
    idx
}


#[test]
fn resumed_item_is_listed_and_action_can_be_attached() {
    // 正例：恢复项可被列出（供 UI 渲染「继续」按钮）并可补动作
    let idx = push_upload_item_with_action("恢复甲.bin", None);
    set_item_state_paused_resume(idx, 25, "abcdef1234567890", 4242);
    let items = resumable_items();
    assert!(
        items.iter().any(|(i, tid, _, p)| *i == idx && *tid == 4242 && *p == 25),
        "恢复项应出现在待续传列表: {:?}",
        items
    );
    set_item_action(
        idx,
        Some(RetryAction::Upload {
            base: "http://127.0.0.1:1".into(),
            token: "t".into(),
            project_id: 1,
            category_id: 7,
            path: std::path::PathBuf::from("nonexistent.bin"),
            name: "恢复甲.bin".into(),
                resume_task_id: None,
        }),
    );
    assert!(retry_action(idx).is_some(), "补动作后应可执行（可继续）");
}

#[test]
fn resumed_item_without_action_is_not_executable() {
    // 反例：未登录 → 恢复项无动作 → 不可立即执行（本地元数据不含凭据）
    let idx = push_upload_item_with_action("恢复乙.bin", None);
    set_item_state_paused_resume(idx, 10, "abcdef1234567890", 4343);
    assert!(retry_action(idx).is_none(), "未补动作前不得可执行");
    assert!(!can_retry(idx), "无动作时不可重试");
}

#[test]
fn snapshot_reflects_failed_state_and_retry_ability() {
    // 正例：失败项快照带状态/重试计数/可重试标志（UI 据此显示「重试」按钮）
    let idx = failed_retryable_item();
    let snaps = local_snapshots();
    let s = snaps.iter().find(|s| s.stable_id == item_id_at(idx).expect("应有稳定 id")).expect("失败项应在快照中");
    assert_eq!(s.state, QueueItemState::Failed);
    assert!(s.can_retry, "有动作且未超限 → 可重试");
    assert!(!s.is_resumable, "普通失败项不是恢复项");
}

#[test]
fn snapshot_marks_resumable_item() {
    // 正例：恢复项快照带 is_resumable（UI 据此显示「继续」按钮）
    let idx = push_upload_item_with_action("恢复丙.bin", None);
    set_item_state_paused_resume(idx, 30, "abcdef1234567890", 4444);
    let snaps = local_snapshots();
    let s = snaps.iter().find(|s| s.stable_id == item_id_at(idx).expect("应有稳定 id")).expect("恢复项应在快照中");
    assert_eq!(s.state, QueueItemState::PausedResume);
    assert!(s.is_resumable, "恢复项应标记 is_resumable");
    assert!(!s.can_retry, "未补动作前不可重试");
    assert_eq!(s.progress, 30);
}
#[test]
fn failed_item_can_retry_until_limit() {
    // 正例：失败项可重试，计数递增；状态文案带 n/上限
    let idx = failed_retryable_item();
    assert!(can_retry(idx), "失败项应可重试");
    assert!(begin_retry(idx), "首次重试应允许");
    let snap = local_upload_items();
    let item = snap.last().expect("队列项仍在");
    assert_eq!(item.retry_count, 1);
    assert_eq!(item.state, QueueItemState::Running);
    assert_eq!(item.retry_limit, DEFAULT_RETRY_LIMIT, "上限外置缺省 3");
    finish_upload_item(idx, false, Some("再次失败".to_string()));
    let snap2 = local_upload_items();
    let item2 = snap2.last().expect("队列项仍在");
    assert_eq!(item2.state, QueueItemState::Failed);
    assert_eq!(item2.state.label(item2.retry_count), "失败 · 重试 1/3");
}

#[test]
fn retry_rejected_after_limit() {
    // 反例：超过重试上限后拒绝再重试（不无限重试）
    let idx = failed_retryable_item();
    for _ in 0..DEFAULT_RETRY_LIMIT {
        assert!(begin_retry(idx), "上限内应允许重试");
        finish_upload_item(idx, false, Some("失败".to_string()));
    }
    assert!(!can_retry(idx), "超限后不可再重试");
    assert!(!begin_retry(idx), "超限后重试应被拒");
    let snap = local_upload_items();
    let item = snap.last().expect("队列项仍在");
    assert_eq!(item.retry_count, DEFAULT_RETRY_LIMIT);
}

#[test]
fn to_manual_switches_to_paused_resume() {
    // 正例：转手动 → 暂停-待续传态（§3.5 状态集「暂停-待续传」——用户手动继续）
    let idx = failed_retryable_item();
    assert!(to_manual(idx), "转手动应成功");
    let snap = local_upload_items();
    let item = snap.last().expect("队列项仍在");
    assert_eq!(item.state, QueueItemState::PausedResume);
    assert_eq!(item.state.label(item.retry_count), "暂停-待续传");
    assert!(retry_action(idx).is_some(), "转手动后仍保留可继续的动作");
}

#[test]
fn download_progress_without_total_keeps_zero() {
    // 反例边界：服务端未给 Content-Length 时不臆造百分比（保持 0，不假装进度）
    let idx = push_download_item_with_action("未知长度.bin", None);
    update_download_progress(idx, 1024, 0);
    let snap = local_upload_items();
    let item = snap.last().expect("队列项仍在");
    assert_eq!(item.progress, 0, "总量未知时进度保持 0");
}

#[test]
fn local_upload_failure_is_visible() {
    // 反例：失败落终态且原因可见（不静默吞）
    let idx = push_upload_item_with_action("测试失败.bin", None);
    finish_upload_item(idx, false, Some("网络中断".to_string()));
    let snap = local_upload_items();
    let item = snap.last().expect("队列项仍在");
    assert_eq!(item.state, QueueItemState::Failed);
    assert_eq!(item.detail.as_deref(), Some("网络中断"));
}
