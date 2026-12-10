//! 上传向导 UI（端侧详设 §3.7 / 原型 视图 E）：文件选择 → 预检结果分区 → 入队传输。
//!
//! 由 `ui.rs` 按主题拆出（规则 22：控制单体文件体量——ui.rs 一度达 843 行超 800 上限）。

use gtk4::prelude::*;
use gtk4::Orientation;

use crate::state::SessionState;
use crate::{flows, SharedApp};

#[derive(Debug, Clone, Default)]
struct ConfirmState {
    /// 待确认的警告条目（主线程读到即弹框）。
    warnings: Option<Vec<String>>,
    /// 用户是否已答复。
    answered: bool,
    /// 用户是否选择「继续」。
    confirmed: bool,
    /// 待展示的预检结果（TASK-047：预检分区面板）。
    precheck: Option<crate::upload_precheck::PrecheckResult>,
    /// 预检面板的用户答复（true=入队传输，false=取消）。
    precheck_answered: Option<bool>,
}


/// 渲染分块位图格（TASK-056：端侧详设 §3.5「分块位图指示（已收块可视化）」）。
///
/// <p>位图为服务端回显（base64；每 bit = 1 块）：**已收块**着色，**未收块**留空。
/// 解码分块位图为「每块是否已确认」的布尔序列（TASK-058：补上此前缺失的解码测试）。
///
/// <p>位图约定（与**服务端实测一致**，2026-07-10 live 取证）：base64 解码后**每 bit = 1 块**，
/// **低位在前**——真实 fixture：上传第 1 块后服务端返回 `AQ==`（0x01 → 块 0 已确认）；
/// 再上传第 2 块后返回 `Aw==`（0x03 → 块 0、1 均已确认）。
///
/// <p>解码失败或总块数非正 → 返回空序列（**不臆造位图**）。
pub fn bitmap_cells(bitmap_b64: &str, total: i64) -> Vec<bool> {
    if total <= 0 || bitmap_b64.is_empty() {
        return Vec::new();
    }
    use base64::Engine as _;
    let Ok(bytes) = base64::engine::general_purpose::STANDARD.decode(bitmap_b64) else {
        return Vec::new();
    };
    (0..total.min(64))
        .map(|idx| {
            let byte = (idx / 8) as usize;
            let bit = (idx % 8) as u32;
            bytes
                .get(byte)
                .map(|b| (b >> bit) & 1 == 1)
                .unwrap_or(false)
        })
        .collect()
}

/// 返回 `(位图容器, 块计数标签)`；无位图时返回 None（不臆造进度）。
pub fn build_bitmap_widget(
    bitmap_b64: &str,
    received: i64,
    total: i64,
) -> Option<(gtk4::Box, gtk4::Label)> {
    if total <= 0 || bitmap_b64.is_empty() {
        return None;
    }
    let cells = bitmap_cells(bitmap_b64, total);
    if cells.is_empty() {
        return None;
    }
    let boxes = gtk4::Box::new(Orientation::Horizontal, 1);
    for (idx, got) in cells.iter().enumerate() {
        let got = *got;
        let cell = gtk4::Box::new(Orientation::Horizontal, 0);
        cell.set_size_request(6, 10);
        if got {
            cell.add_css_class("success");
            cell.set_tooltip_text(Some(&format!("块 {} 已确认", idx + 1)));
        }
        boxes.append(&cell);
    }
    let count = gtk4::Label::new(Some(&format!("块 {}/{}", received, total)));
    count.set_halign(gtk4::Align::Start);
    Some((boxes, count))
}

/// 队列行 UI 登记表（TASK-051）：队列索引 → 行控件（标签 + 按钮区）。
///
/// <p>队列项状态由后台线程改写（进度/成功/失败/重试），UI 需能同步——故登记行控件并由
/// 主线程定时刷新（原型 视图 F：失败项行内含「重试」「转手动」按钮）。
pub struct QueueRows {
    /// 行登记：(稳定项 id, 状态标签, 按钮区, 位图容器)。
    ///
    /// <p>存**稳定 id**而非索引（TASK-054：放弃某项会移除队列项 → 索引漂移，按 id 才安全）。
    /// 位图容器用于 TASK-056「已收块可视化」（按快照重建位图格）。
    pub items: std::rc::Rc<std::cell::RefCell<Vec<(u64, gtk4::Label, gtk4::Box, gtk4::Box)>>>,
}

impl QueueRows {
    /// 新建登记表。
    pub fn new() -> Self {
        QueueRows {
            items: std::rc::Rc::new(std::cell::RefCell::new(Vec::new())),
        }
    }

    /// 登记一行（按稳定项 id；上传/下载/导出项均可）。
    pub fn register(
        &self,
        stable_id: u64,
        label: gtk4::Label,
        buttons: gtk4::Box,
        bitmap_box: gtk4::Box,
    ) {
        self.items
            .borrow_mut()
            .push((stable_id, label, buttons, bitmap_box));
    }

    /// 丢弃一行登记（项被放弃/移除后调用——按 id 定位，不受索引漂移影响）。
    pub fn discard(&self, stable_id: u64) {
        self.items.borrow_mut().retain(|(id, _, _, _)| *id != stable_id);
    }

    /// 刷新所有行：按队列当前状态更新标签文本与按钮可见性。
    pub fn refresh(&self) {
        let snaps = crate::transfer_queue::local_snapshots();
        let rows = self.items.borrow();
        for (stable_id, label, buttons, bitmap_box) in rows.iter() {
            let Some(s) = snaps.iter().find(|s| s.stable_id == *stable_id) else {
                continue;
            };
            let arrow = match s.direction {
                crate::transfer_queue::TransferDirection::Upload => "⬆",
                crate::transfer_queue::TransferDirection::Download => "⬇",
                crate::transfer_queue::TransferDirection::Export => "⤓",
            };
            let state_text = s
                .state
                .label(s.retry_count);
            let mut text = format!("{} {} — {}", arrow, s.name, state_text);
            if s.progress > 0 {
                text.push_str(&format!(" {}%", s.progress));
        // TASK-057：客户端自测估算均速（服务端不返回速率 → 文案明示「均速」）
        if let Some(bps) = s.speed_bps {
            text.push_str(&format!(" 均速 {:.1} MB/s", bps as f64 / (1024.0 * 1024.0)));
        }
            }
            if let Some(n) = s.note.as_ref() {
                text.push_str(&format!("（{}）", n));
            }
            if let Some(d) = s.detail.as_ref() {
                text.push_str(&format!(" · {}", d));
            }
            label.set_text(&text);
            // TASK-056：按快照重建位图格（已收块着色 + 块 N/M）
            {
                while let Some(child) = bitmap_box.first_child() {
                    bitmap_box.remove(&child);
                }
                if let (Some(b64), Some(received), Some(total)) = (
                    s.bitmap_b64.as_ref(),
                    s.received_chunks,
                    s.total_chunks,
                ) {
                    if let Some((boxes, count)) = build_bitmap_widget(b64, received, total) {
                        bitmap_box.append(&boxes);
                        bitmap_box.append(&count);
                    }
                }
            }
            // 按钮可见性：失败 → 重试/转手动；暂停-待续传 → 继续（原型 视图 F）
            // GTK4：Box 无 children()——用 first_child/next_sibling 遍历
            let mut child = buttons.first_child();
            while let Some(c) = child {
                let name = c.widget_name();
                let visible = match name.as_str() {
                    "retry" => s.state == crate::transfer_queue::QueueItemState::Failed && s.can_retry,
                    "manual" => s.state == crate::transfer_queue::QueueItemState::Failed,
                    "resume" => s.is_resumable,
                    // TASK-054：放弃按钮对**终态项**可见（失败/完成/待续传均可清退）
                    "abandon" => !matches!(
                        s.state,
                        crate::transfer_queue::QueueItemState::Queued
                            | crate::transfer_queue::QueueItemState::Running
                    ),
                    _ => true,
                };
                c.set_visible(visible);
                child = c.next_sibling();
            }
        }
    }
}
/// 渲染待续传（重启恢复）队列项——每项带「继续」按钮（TASK-050）。
///
/// <p>「继续」需当前会话凭据（本地元数据不含凭据）→ 未登录时按钮禁用并提示；
/// 已登录则用本地元数据（路径/sha/task_id/category）重建 `RetryAction::Upload` →
/// 服务端按同 sha 复用既有任务并按位图续传。
pub fn render_resumable_items(
    queue_col: &gtk4::Box,
    app_state: &SharedApp,
    window: &gtk4::ApplicationWindow,
    queue_rows: &std::rc::Rc<std::cell::RefCell<QueueRows>>,
) {
    let items = crate::transfer_queue::resumable_items();
    for (idx, task_id, name, percent) in items {
        let Some(meta) = crate::upload_resume::find_meta(task_id) else {
            continue;
        };
        let row = gtk4::Box::new(Orientation::Horizontal, 6);
        // TASK-056：位图容器（已收块可视化）
        let bitmap_box = gtk4::Box::new(Orientation::Horizontal, 4);
        let label = gtk4::Label::new(Some(&format!(
            "⏸ {} — 暂停-待续传（{}%）",
            name,
            percent
        )));
        label.set_halign(gtk4::Align::Start);
        row.append(&label);
        // TASK-054：稳定 id（放弃项会移除队列项 → 索引会漂移，UI 全部按 id 操作）
        let stable_id = crate::transfer_queue::item_id_at(idx).unwrap_or(0);
        let sid = stable_id;
        let btn = gtk4::Button::with_label("继续");
        btn.add_css_class("suggested-action");
        let st = app_state.clone();
        let meta2 = meta.clone();
        btn.connect_clicked(move |_| {
            // 当前会话凭据（本地元数据不含凭据——需登录后才可继续）
            let (base, token, project_id) = {
                let s = st.borrow();
                let token = match &s.session {
                    crate::state::SessionState::LoggedIn { token, .. } => token.clone(),
                    _ => String::new(),
                };
                (s.base_addr.clone().unwrap_or_default(), token, s.biz.current_project)
            };
            if token.is_empty() {
                // 未登录：本地元数据不含凭据 → 不构造动作（按钮保持可见但不生效）
                return;
            }
            let path = std::path::PathBuf::from(&meta2.path);
            let Some(idx_now) = crate::transfer_queue::index_of_id(sid) else {
                return;
            };
            crate::transfer_queue::set_item_action(
                idx_now,
                Some(crate::transfer_queue::RetryAction::Upload {
                    base,
                    token,
                    project_id,
                    category_id: meta2.category_id,
                    path,
                    name: meta2.file_name.clone(),
                    // TASK-053：续传场景带服务端任务 id → 执行前做服务端二次校验
                    resume_task_id: Some(meta2.task_id),
                }),
            );
            crate::transfer_queue::execute_retry(idx_now);
        });
        btn.set_widget_name("resume");
        // TASK-054：放弃（清退该恢复项）
        let btn_abandon = gtk4::Button::with_label("放弃");
        btn_abandon.set_widget_name("abandon");
        row.append(&btn);
        row.append(&btn_abandon);
        row.append(&bitmap_box);
        queue_col.append(&row);
        // TASK-054：按稳定 id 登记与操作（放弃项后索引会漂移）
        let b_abandon = btn_abandon.clone();
        let rows_for_abandon = queue_rows.clone();
        let win_for_abandon = window.clone();
        let task_id_for_abandon = task_id;
        b_abandon.connect_clicked(move |_| {
            // TASK-055：分级确认——队列「放弃」是**本地可逆**动作（不同于回收站「彻底删除」的
            // 服务端不可逆），故用轻量确认并明示影响范围；确认后同时清本地续传元数据
            //（否则下次启动又把该任务恢复出来 → 「放弃」被复活，违背用户意图）。
            let dialog = gtk4::MessageDialog::builder()
                .transient_for(&win_for_abandon)
                .modal(true)
                .message_type(gtk4::MessageType::Warning)
                .buttons(gtk4::ButtonsType::OkCancel)
                .text("放弃该队列项？")
                .secondary_text("仅清除本地队列项与本地续传记录；不影响服务端已上传内容，也不删除本地文件。")
                .build();
            let rows2 = rows_for_abandon.clone();
            dialog.connect_response(move |dlg, resp| {
                if resp == gtk4::ResponseType::Ok {
                    crate::upload_resume::abandon_resume_task(sid, task_id_for_abandon);
                    rows2.borrow().discard(sid);
                }
                dlg.close();
            });
            dialog.show();
        });
        // TASK-051：登记到统一行表（定时刷新按状态更新标签与按钮可见性）
        queue_rows
            .borrow()
            .register(stable_id, label, row.clone(), bitmap_box.clone());
    }
}

/// 构建上传向导区块（进度条 + 重名提醒行 + 传输队列 + 上传按钮）。
///
/// 返回传输队列容器（供调用方后续刷新队列项）。
pub fn build_upload_section(
    app_state: &SharedApp,
    window: &gtk4::ApplicationWindow,
    status: &gtk4::Label,
) -> (gtk4::Box, gtk4::Box) {
    // 本区块自持容器（GTK4：child 由 parent 持有——page 须由调用方保留）
    let page = gtk4::Box::new(Orientation::Vertical, 6);
    // ---- TASK-029：上传向导（FileChooser+进度条+传输队列） ----
    let progress = gtk4::ProgressBar::new();
    progress.set_text(Some("上传待触发"));
    progress.set_show_text(true);
    page.append(&progress);
    // TASK-044：重名提醒行（P7 开关控制；告知性，不阻断上传）
    let notice_label = gtk4::Label::new(Some(""));
    notice_label.set_halign(gtk4::Align::Start);
    notice_label.set_visible(false);
    page.append(&notice_label);
    let queue_title = gtk4::Label::new(Some("传输队列（进行/失败重试位）"));
    queue_title.set_halign(gtk4::Align::Start);
    page.append(&queue_title);
    let queue_col = gtk4::Box::new(Orientation::Vertical, 2);
    // TASK-051：队列行登记表（标签 + 按状态按钮；后台线程改状态 → 主线程定时刷新）
    let queue_rows = std::rc::Rc::new(std::cell::RefCell::new(QueueRows::new()));
    page.append(&queue_col);
    let btn_upload = gtk4::Button::with_label("上传素材（选择文件）");
    btn_upload.add_css_class("suggested-action");
    {
        let st = app_state.clone();
        let window = window.clone();
        let progress = progress.clone();
        let queue_col = queue_col.clone();
        let notice_label = notice_label.clone();
        let status = status.clone();
        // TASK-046：命名警告确认状态（共享状态轮询——避免跨闭包移动 Sender）
        let confirm_state = std::sync::Arc::new(std::sync::Mutex::new(ConfirmState::default()));
        {
            let state = confirm_state.clone();
            let win_for_confirm = window.clone();
            gtk4::glib::timeout_add_local(std::time::Duration::from_millis(100), move || {
                // TASK-047：优先展示预检分区面板（视图 E）——有预检结果待展示时先弹面板
                let pending_precheck = {
                    let mut g = state.lock().unwrap();
                    if g.precheck_answered.is_none() {
                        g.precheck.take()
                    } else {
                        None
                    }
                };
                if let Some(pr) = pending_precheck {
                    let panel = crate::upload_precheck::build_precheck_panel(&pr);
                    let dialog = gtk4::Dialog::builder()
                        .transient_for(&win_for_confirm)
                        .modal(true)
                        .title("上传向导 · 预检结果")
                        .build();
                    dialog.content_area().append(&panel.root);
                    let state2 = state.clone();
                    let confirm_btn = panel.confirm_btn.clone();
                    let cancel_btn = panel.cancel_btn.clone();
                    confirm_btn.connect_clicked(move |_| {
                        let mut g = state2.lock().unwrap();
                        g.precheck_answered = Some(true);
                    });
                    let state3 = state.clone();
                    cancel_btn.connect_clicked(move |_| {
                        let mut g = state3.lock().unwrap();
                        g.precheck_answered = Some(false);
                    });
                    let state4 = state.clone();
                    dialog.connect_response(move |dlg, _resp| {
                        let mut g = state4.lock().unwrap();
                        if g.precheck_answered.is_none() {
                            g.precheck_answered = Some(false);
                        }
                        dlg.close();
                    });
                    dialog.show();
                    return gtk4::glib::ControlFlow::Continue;
                }
                let pending = {
                    let g = state.lock().unwrap();
                    if g.answered {
                        None
                    } else {
                        g.warnings.clone()
                    }
                };
                let Some(warnings) = pending else {
                    return gtk4::glib::ControlFlow::Continue;
                };
                let dialog = gtk4::MessageDialog::builder()
                    .transient_for(&win_for_confirm)
                    .modal(true)
                    .message_type(gtk4::MessageType::Warning)
                    .buttons(gtk4::ButtonsType::OkCancel)
                    .text("命名警告（可继续）")
                    .secondary_text(&warnings.join("\n"))
                    .build();
                let state2 = state.clone();
                dialog.connect_response(move |dlg, resp| {
                    let ok = resp == gtk4::ResponseType::Ok;
                    {
                        let mut g = state2.lock().unwrap();
                        g.answered = true;
                        g.confirmed = ok;
                    }
                    dlg.close();
                });
                dialog.show();
                gtk4::glib::ControlFlow::Continue
            });
        }

        // TASK-051：闭包按 move 捕获——外层先 clone 一份供闭包使用（否则外层被 move 走后无法渲染恢复项）
        let queue_rows_click = queue_rows.clone();
        btn_upload.connect_clicked(move |_| {
            // 跨 Fn 闭包需每次 clone（gtk4 闭包是 Fn；内层闭包会 move 掉捕获值）
            let confirm_state = confirm_state.clone();
            let creds = {
                let s = st.borrow();
                (s.base_addr.clone(), match &s.session {
                    SessionState::LoggedIn { token, .. } => Some(token.clone()),
                    _ => None,
                })
            };
            let (Some(base), Some(token)) = creds else {
                status.set_text("上传前需连接并登录");
                return;
            };
            let pid = st.borrow().biz.current_project;
            // TASK-046：大小上限（主线程读，移入工作线程——Rc 非 Send）
            let max_bytes = st.borrow().config.upload_max_file_size;
            // TASK-044：P7 开关（主线程读，移入工作线程）
            let dup_warning = st.borrow().config.duplicate_name_warning_enabled;
            if pid <= 0 {
                status.set_text("上传前需先选项目");
                return;
            };
            let dialog = gtk4::FileChooserNative::new(
                Some("选择要上传的素材文件"),
                Some(&window),
                gtk4::FileChooserAction::Open,
                Some("上传"),
                Some("取消"),
            );
            let st2 = st.clone();
            let progress2 = progress.clone();
            let queue_col2 = queue_col.clone();
            let queue_rows = queue_rows_click.clone();
            let status2 = status.clone();
            // 跨 Fn 闭包需每次 clone（gtk4 闭包是 Fn 而非 FnOnce）
            let notice_label2 = notice_label.clone();
            // TASK-055：放弃确认框需要窗口句柄（闭包按 move 捕获 → 提前 clone）
            let window_for_abandon = window.clone();
            dialog.connect_response(move |dlg, resp| {
                    // 跨 Fn 闭包需每次 clone
                    let confirm_state = confirm_state.clone();
                if resp != gtk4::ResponseType::Accept {
                    return;
                };
                let Some(file) = dlg.file() else { return; };
                let Some(path) = file.path() else { return; };
                let name = path.file_name().map(|s| s.to_string_lossy().to_string()).unwrap_or_default();
                // F3.1 G-D05：上传前校验（0 字节/空 zip/路径穿越）——失败即止不建行
                if let Err(reason) = flows::validate_upload_file(&path) {
                    status2.set_text(&format!("上传拒绝：{}", reason));
                    return;
                }
                // TASK-050：目标目录在主线程取一次（队列项需真实 category_id 才能正确续传；
                // 工作线程复用同一结果——避免重复请求）
                let cats = flows::list_categories_flow(&base, 8000, &token, pid).unwrap_or_default();
                let cat = cats.first().map(|c| c.0).unwrap_or(0);
                let cat_name = cats
                    .iter()
                    .find(|c| c.0 == cat)
                    .map(|c| c.1.trim().to_string())
                    .unwrap_or_default();
                // TASK-051：队列行 = 标签 + 按钮区（失败后按状态显示「重试」「转手动」）
                let row = gtk4::Label::new(Some(&format!("⬆ {} — 上传中…", name)));
                row.set_halign(gtk4::Align::Start);
                let row_box = gtk4::Box::new(Orientation::Horizontal, 6);
                // TASK-056：位图容器（已收块可视化）
                let bitmap_box = gtk4::Box::new(Orientation::Horizontal, 4);
                row_box.append(&row);
                let btn_box = gtk4::Box::new(Orientation::Horizontal, 4);
                let btn_retry = gtk4::Button::with_label("重试");
                btn_retry.set_widget_name("retry");
                btn_retry.set_visible(false);
                let btn_manual = gtk4::Button::with_label("转手动");
                btn_manual.set_widget_name("manual");
                btn_manual.set_visible(false);
                // TASK-054：放弃（清退该队列项）——失败/作废项可被移除
                let btn_abandon = gtk4::Button::with_label("放弃");
                btn_abandon.set_widget_name("abandon");
                btn_abandon.set_visible(false);
                btn_box.append(&btn_retry);
                btn_box.append(&btn_manual);
                btn_box.append(&btn_abandon);
                row_box.append(&btn_box);
                row_box.append(&bitmap_box);
                queue_col2.append(&row_box);
                // TASK-040：登记 P6 队列项（上传方向——队列视图统一承载上传/导出）
                // TASK-042：带重试动作（失败后可重试/转手动——§3.5 状态集「失败-重试 n/3」）
                // TASK-057：文件总大小（本地文件元数据；速率估算用）
                let upload_total_bytes = std::fs::metadata(&path)
                    .map(|m| m.len())
                    .unwrap_or(0);
                let queue_index = crate::transfer_queue::push_upload_item_with_action_and_size(
                    &name,
                    Some(crate::transfer_queue::RetryAction::Upload {
                        base: base.clone(),
                        token: token.clone(),
                        project_id: pid,
                        // TASK-050：续传必须回原目录（category）
                        category_id: cat,
                        path: std::path::PathBuf::from(&path),
                        name: name.clone(),
                        resume_task_id: None,
                    }),
                    upload_total_bytes,
                );
                // TASK-051：登记行（队列索引 → UI 控件），供定时刷新与按钮动作
                // TASK-054：按稳定 id 登记（放弃项后索引会漂移）
                let stable_id = crate::transfer_queue::item_id_at(queue_index).unwrap_or(0);
                queue_rows.borrow().register(stable_id, row.clone(), btn_box.clone(), bitmap_box.clone());
                // TASK-051：按钮动作（重试 = execute_retry；转手动 = to_manual）
                {
                    // TASK-054：按稳定 id 操作（放弃某项会移除队列项 → 索引会漂移）
                    let sid = stable_id;
                    let b_retry = btn_retry.clone();
                    b_retry.connect_clicked(move |_| {
                        if let Some(idx) = crate::transfer_queue::index_of_id(sid) {
                            crate::transfer_queue::execute_retry(idx);
                        }
                    });
                    let b_manual = btn_manual.clone();
                    b_manual.connect_clicked(move |_| {
                        if let Some(idx) = crate::transfer_queue::index_of_id(sid) {
                            crate::transfer_queue::to_manual(idx);
                        }
                    });
                    // 放弃：移除队列项 + 移除该行（按 id，索引漂移不影响其它行）
                    let b_abandon = btn_abandon.clone();
                    let rows_for_abandon = queue_rows.clone();
                    let win_for_abandon = window_for_abandon.clone();
                    b_abandon.connect_clicked(move |_| {
                        // TASK-055：分级确认（本地可逆动作，用轻量确认并明示影响范围）
                        let dialog = gtk4::MessageDialog::builder()
                            .transient_for(&win_for_abandon)
                            .modal(true)
                            .message_type(gtk4::MessageType::Warning)
                            .buttons(gtk4::ButtonsType::OkCancel)
                            .text("放弃该队列项？")
                            .secondary_text("仅清除本地队列项；不影响服务端已上传内容，也不删除本地文件。")
                            .build();
                        let rows2 = rows_for_abandon.clone();
                        dialog.connect_response(move |dlg, resp| {
                            if resp == gtk4::ResponseType::Ok {
                                crate::transfer_queue::remove_item_by_id(sid);
                                rows2.borrow().discard(sid);
                            }
                            dlg.close();
                        });
                        dialog.show();
                    });
                }
                status2.set_text(&format!("上传中：{}", name));
                let base = base.clone();
                let token = token.clone();
                let row = row.clone();
                let status3 = status2.clone();
                let progress3 = progress2.clone();
                // TASK-029：工作线程跑上传流，进度/终态经 glib channel 回主线程（控件非 Send）
                enum UploadMsg {
                    Progress(f64),
                    Done(String, String),
                    /// TASK-044：重名提醒（告知性，不阻断上传）
                    Notice(String),
                }
                // GTK 主线程收发：std mpsc + glib timeout 轮询（gtk4 0.9 无 MainContext::channel）
                let (tx_msg, rx_msg) = std::sync::mpsc::channel::<UploadMsg>();
                let rx_shared = std::sync::Arc::new(std::sync::Mutex::new(rx_msg));
                { 
                    let rx_msg = rx_shared.clone();
                    let progress3 = progress3.clone();
                    let status3 = status3.clone();
                    let row3 = row.clone();
                let notice_label3 = notice_label2.clone();
                    let st2 = st2.clone();
                    gtk4::glib::timeout_add_local(std::time::Duration::from_millis(50), move || {
                        loop {
                            let msg = { rx_msg.lock().unwrap().try_recv() };
                            match msg {
                                Ok(UploadMsg::Progress(frac)) => {
                                    progress3.set_fraction(frac);
                                    progress3.set_text(Some(&format!("上传进度 {:.0}%", frac * 100.0)));
                                    crate::transfer_queue::update_upload_progress(
                                        queue_index,
                                        (frac * 100.0).round() as i64,
                                    );
                                }
                                Ok(UploadMsg::Notice(text)) => {
                                    // 重名提醒行（P7 开关控制是否下发；告知性，不阻断上传）
                                    notice_label3.set_text(&text);
                                    notice_label3.set_visible(true);
                                }
                                Ok(UploadMsg::Done(row_text, status_text)) => {
                                    // TASK-040：上传终态落队列项（成功/失败均可见——失败原因不丢）
                                    crate::transfer_queue::finish_upload_item(
                                        queue_index,
                                        row_text.starts_with('✓'),
                                        Some(status_text.clone()),
                                    );
                                    row3.set_text(&row_text);
                                    status3.set_text(&status_text);
                                    // 上传完成即刷新素材数据（TASK-032：此前 st2 克隆未接线，
                                    // 上传后需手点「刷新素材列表」才见新素材——半成品补完）
                                    let mut s = st2.borrow_mut();
                                    s.refresh_assets();
                                    status3.set_text(&s.status_line);
                                    return gtk4::glib::ControlFlow::Break;
                                }
                                Err(_) => return gtk4::glib::ControlFlow::Continue,
                            }
                        }
                    });
                };
                std::thread::spawn(move || {
                    let confirm_state = confirm_state.clone();
                    let confirm_state = confirm_state.clone();
                    // TASK-050：cat / cat_name 已在主线程取好（随线程移入）
                    // TASK-044：P7「上传前重名提醒」开关（主线程读取后随线程移入——Rc 非 Send）
                    // TASK-046：大小上限（主线程读，移入工作线程——Rc 非 Send）
                    let result = flows::upload_file_flow_checked(
                        &base, 15000, &token, pid, cat, &path,
                        Some(max_bytes),
                        |frac| {
                            let _ = tx_msg.send(UploadMsg::Progress(frac));
                        },
                        &mut |text| {
                            // TASK-044：P7 开关控制重名提醒是否展示
                            if dup_warning {
                                let _ = tx_msg.send(UploadMsg::Notice(text));
                            }
                        },
                        &mut |warnings| {
                            // 写入待确认警告 → 等主线程弹框答复（共享状态轮询）
                            {
                                let mut g = confirm_state.lock().unwrap();
                                g.warnings = Some(warnings.to_vec());
                                g.answered = false;
                                g.confirmed = false;
                            }
                            let deadline = std::time::Instant::now() + std::time::Duration::from_secs(300);
                            loop {
                                let answered = confirm_state.lock().unwrap().answered;
                                if answered {
                                    break;
                                }
                                if std::time::Instant::now() > deadline {
                                    return false;
                                }
                                std::thread::sleep(std::time::Duration::from_millis(100));
                            }
                            confirm_state.lock().unwrap().confirmed
                        },
                        &mut |pr| {
                            // TASK-048：补目标目录名（复用已取到的目录树结果，零额外请求）
                            let mut pr_owned = pr.clone();
                            pr_owned.category_name = Some(cat_name.clone());
                            // TASK-047：预检分区面板——写共享状态，等主线程弹模态并取答复
                            {
                                let mut g = confirm_state.lock().unwrap();
                                g.precheck = Some(pr_owned.clone());
                                g.precheck_answered = None;
                            }
                            let deadline = std::time::Instant::now() + std::time::Duration::from_secs(300);
                            loop {
                                let ans = confirm_state.lock().unwrap().precheck_answered;
                                if let Some(a) = ans {
                                    return a;
                                }
                                if std::time::Instant::now() > deadline {
                                    return false;
                                }
                                std::thread::sleep(std::time::Duration::from_millis(100));
                            }
                        },
                        // TASK-056：位图回传 → 队列项「已收块可视化」（服务端 get_task 回显的真实数据）
                        &mut |b64, received, total| {
                            crate::transfer_queue::update_upload_bitmap(queue_index, b64, received, total);
                        },
                    );
                    let _ = tx_msg.send(match result {
                        Ok(done) => UploadMsg::Done(
                            format!("✓ {} — 已入库（asset {}）", name, done.asset_id),
                            format!("上传完成：asset {}", done.asset_id),
                        ),
                        Err(e) => UploadMsg::Done(
                            format!("✗ {} — 失败（重试位）：{}", name, e),
                            "上传失败（见传输队列）".to_string(),
                        ),
                    });
                });
            });
            dialog.show();
        });
    };
    page.append(&btn_upload);
    // TASK-050：重启后从本地元数据恢复未完成任务 → 渲染为「暂停-待续传」项并附「继续」按钮
    // TASK-052：本地元数据保留期（配置外置；过期即清理——服务端任务 expire_at 过后恢复必然失败）
    let retention_days = app_state.borrow().config.upload_meta_retention_days;
    let restored = crate::upload_resume::recover_paused_tasks(retention_days);
    if restored > 0 {
        eprintln!("[resume] 已从本地元数据恢复 {} 个待续传任务", restored);
        render_resumable_items(&queue_col, app_state, window, &queue_rows);
    }
    // TASK-051：队列行定时刷新（后台线程改状态 → 主线程同步标签与按钮）
    {
        let rows = queue_rows.clone();
        gtk4::glib::timeout_add_local(std::time::Duration::from_millis(300), move || {
            rows.borrow().refresh();
            gtk4::glib::ControlFlow::Continue
        });
    }
    (page, queue_col)
}

#[cfg(test)]
mod bitmap_tests {
    use super::*;

    #[test]
    fn bitmap_cells_marks_first_chunk_from_real_fixture() {
        // 正例：**服务端实测 fixture**——上传第 1 块后返回 AQ==（0x01 → 块 0 已确认）
        let cells = bitmap_cells("AQ==", 3);
        assert_eq!(cells, vec![true, false, false]);
    }

    #[test]
    fn bitmap_cells_marks_two_chunks_from_real_fixture() {
        // 正例：**服务端实测 fixture**——上传第 2 块后返回 Aw==（0x03 → 块 0、1 均已确认）
        let cells = bitmap_cells("Aw==", 3);
        assert_eq!(cells, vec![true, true, false]);
    }

    #[test]
    fn bitmap_cells_empty_on_invalid_input() {
        // 反例：非法 base64 / 空串 / 总块数非正 → 空序列（不得臆造位图）
        assert!(bitmap_cells("!!!not-base64!!!", 3).is_empty());
        assert!(bitmap_cells("", 3).is_empty());
        assert!(bitmap_cells("AQ==", 0).is_empty());
    }

    #[test]
    fn bitmap_cells_missing_bytes_count_as_unconfirmed() {
        // 反例：位图字节数不足总块数 → 缺失部分视为未确认（不越界、不臆造）
        let cells = bitmap_cells("AQ==", 20);
        assert_eq!(cells.len(), 20);
        assert!(cells[0]);
        assert!(cells[1..].iter().all(|v| !*v));
    }
}
