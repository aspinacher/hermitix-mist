//! 客户端页面装配（登录页 / 业务主页 / 状态标签 / 按钮行）。
//!
//! 由 main.rs 按主题拆出（规则 22：页面装配与状态逻辑分文件，控制单体文件体量）。
//! 业务状态与动作方法见 main.rs 的 MistApp——本页只做控件装配与事件接线。

use crate::config::ClientConfig;
use crate::state::{ConnState, SessionState};
use crate::{admin, recycle, MistApp, SharedApp, CLIENT_VERSION};
use gtk4::prelude::*;
use gtk4::{Orientation, PolicyType, Stack};

/// TASK-046：命名警告确认状态（主线程弹框、工作线程轮询答复）。


fn conn_text(app: &MistApp) -> String {
    match &app.conn {
        ConnState::Idle => "连接：未开始（点『解析服务端地址』）".into(),
        ConnState::Connecting { source, addr } => {
            format!("连接：尝试中（{} → {}）", source.label(), addr)
        }
        ConnState::Connected { source, addr } => {
            format!("连接：已连接（{} → {}）", source.label(), addr)
        }
        ConnState::FailedStayManual { addr, reason } => {
            format!("连接：失败停留手输（{}：{}）", addr, reason)
        }
    }
}

/// 刷新业务主页顶部三标签（连接/会话/版本）——此前三标签创建后从未 set_text，恒为空。
///
/// 统一入口：任何状态迁移后调用一次，三标签与状态机保持同步（避免各处漏刷）。
fn refresh_status_labels(
    app: &MistApp,
    conn_label: &gtk4::Label,
    session_label: &gtk4::Label,
    version_label: &gtk4::Label,
    health_label: &gtk4::Label,
) {
    conn_label.set_text(&conn_text(app));
    session_label.set_text(&session_text(app));
    version_label.set_text(&version_text(app));
    health_label.set_text(&health_text(app));
}

/// 健康状态文本（20 §4.6：聚合 MySQL/RustFS 探活；未检查时显式说明）。
fn health_text(app: &MistApp) -> String {
    if app.health_text.is_empty() {
        "健康：未检查".to_string()
    } else {
        format!("健康：{}", app.health_text)
    }
}

fn session_text(app: &MistApp) -> String {
    match &app.session {
        SessionState::LoggedOut => "会话：未登录".into(),
        SessionState::LoggedIn { expire_at, .. } => format!("会话：已登录（到期 {}）", expire_at),
        SessionState::Expired => "会话：已过期，请重新登录".into(),
    }
}

fn version_text(app: &MistApp) -> String {
    if app.version_hint.update_available {
        format!(
            "版本：有新版本 {}（当前 {}）",
            app.version_hint.current.clone().unwrap_or_default(),
            CLIENT_VERSION,
        )
    } else {
        format!("版本：当前 {}（未检查或已最新）", CLIENT_VERSION)
    }
}

/// 动态按钮行重建（项目切换器/素材列表共用）：清空容器后逐项装按钮。
fn rebuild_button_row(container: &gtk4::Box, entries: &[(String, i64)], current: i64, st: &SharedApp, on_pick: fn(&mut MistApp, i64)) {
    while let Some(child) = container.first_child() {
        container.remove(&child);
    }
    for (label, id) in entries {
        let btn_text = if *id == current {
            format!("▶ {}", label)
        } else {
            label.clone()
        };
        let btn = gtk4::Button::with_label(&btn_text);
        let st = st.clone();
        let id = *id;
        btn.connect_clicked(move |_| {
            let mut s = st.borrow_mut();
            on_pick(&mut s, id);
        });
        container.append(&btn);
    }
}

pub fn build_login_page(app_state: &SharedApp, stack: &Stack, main_page: &gtk4::Box) -> gtk4::Box {
    let page = gtk4::Box::new(Orientation::Vertical, 12);
    page.set_margin_top(48);
    page.set_margin_bottom(48);
    page.set_margin_start(64);
    page.set_margin_end(64);
    page.set_valign(gtk4::Align::Center);
    page.set_halign(gtk4::Align::Center);

    let title = gtk4::Label::new(Some("hermitix-mist 登录"));
    title.add_css_class("title-1");
    page.append(&title);

    let entry_user = gtk4::Entry::new();
    entry_user.set_placeholder_text(Some("用户名"));
    let entry_pass = gtk4::Entry::new();
    entry_pass.set_placeholder_text(Some("口令"));
    entry_pass.set_visibility(false);
    page.append(&entry_user);
    page.append(&entry_pass);

    let status = gtk4::Label::new(Some("就绪"));
    page.append(&status);

    let row = gtk4::Box::new(Orientation::Horizontal, 8);
    let btn_resolve = gtk4::Button::with_label("解析服务端地址（mDNS>手动）");
    let btn_default = gtk4::Button::with_label("使用默认地址");
    // 手动输入入口常驻（端侧详设 §3.9 态 1：不被发现中禁用）
    let btn_manual = gtk4::Button::with_label("手动输入…");
    let btn_login = gtk4::Button::with_label("登录");
    btn_login.add_css_class("suggested-action");
    row.append(&btn_resolve);
    row.append(&btn_default);
    row.append(&btn_manual);
    row.append(&btn_login);
    page.append(&row);

    {
        let st = app_state.clone();
        let status = status.clone();
        btn_resolve.connect_clicked(move |_| {
            let mut s = st.borrow_mut();
            s.resolve_connection();
            status.set_text(&s.status_line);
        });
    }
    {
        let st = app_state.clone();
        let status = status.clone();
        btn_default.connect_clicked(move |_| {
            let mut s = st.borrow_mut();
            s.fallback_default();
            status.set_text(&s.status_line);
        });
    }
    {
        // 手动输入（端侧详设 §3.9 态 3：地址+端口输入；失败行内错误 + 停留本界面）
        let st = app_state.clone();
        let status = status.clone();
        btn_manual.connect_clicked(move |_| {
            let cfg = { st.borrow().config.clone() };
            // 内层闭包各自 clone——Fn 闭包多次调用时不可 move 外层捕获（E0507）
            let st2 = st.clone();
            let status2 = status.clone();
            crate::settings::build_manual_connect_panel(&cfg, move |host, port| {
                let mut s = st2.borrow_mut();
                s.connect_manual(&host, port);
                status2.set_text(&s.status_line);
            });
        });
    }
    {
        let st = app_state.clone();
        let status = status.clone();
        let stack = stack.clone();
        let main_page = main_page.clone();
        let entry_user = entry_user.clone();
        let entry_pass = entry_pass.clone();
        btn_login.connect_clicked(move |_| {
            let logged_in = {
                let mut s = st.borrow_mut();
                s.login_username = entry_user.text().to_string();
                s.login_password = entry_pass.text().to_string();
                s.do_login();
                status.set_text(&s.status_line);
                if s.session.is_logged_in() {
                    s.refresh_projects();
                    // 登录成功后做一次版本检查——版本提示位（version_hint）此前无调用点，
                    // 业务主页「版本：」标签恒为「未检查或已最新」（TASK-032 接线）。
                    s.do_version_check();
                    true
                } else {
                    false
                }
            };
            // 借用在上面的作用域内已释放——此处再 borrow 挂 P9（否则 RefCell 双重借 panics）
            if logged_in {
                stack.set_visible_child(&main_page);
                // P9 挂载：仅系统管理员（H4 越权入口不渲染）
                {
                    let s = st.borrow();
                    let ctx = admin::AdminContext {
                        token: match &s.session {
                            SessionState::LoggedIn { token, .. } => token.clone(),
                            _ => String::new(),
                        },
                        base_addr: s.base_addr.clone().unwrap_or_default(),
                        project_id: s.biz.current_project,
                        timeout_ms: s.config.timeout_ms,
                        is_sys_admin: s.session.is_sys_admin(),
                    };
                    admin::update_mount_context(ctx);
                }
                admin::mount_on_login();

                // P10 回收站挂载（H4：项目管理员/系统管理员渲染——普通成员不渲染）
                {
                    let s = st.borrow();
                    let ctx = recycle::RecycleContext {
                        token: match &s.session {
                            SessionState::LoggedIn { token, .. } => token.clone(),
                            _ => String::new(),
                        },
                        base_addr: s.base_addr.clone().unwrap_or_default(),
                        project_id: Some(s.biz.current_project),
                        timeout_ms: s.config.timeout_ms,
                        is_sys_admin: s.session.is_sys_admin(),
                        can_see: s
                            .session
                            .can_see_recycle(Some(s.biz.current_project)),
                    };
                    recycle::update_mount_context(ctx);
                }
                recycle::mount_on_login();
            }
        });
    }
    page
}

/// 版本面板+详情行重绘（动作位与素材点击两处共用）。
fn refresh_versions_widgets(s: &MistApp, versions_col: &gtk4::Box, detail_label: &gtk4::Label) {
    if let Some(a) = s.biz.selected_asset.clone() {
        detail_label.set_text(&format!("详情/版本面板：{}（id={}，状态 {}）", a.name, a.id, a.status));
    } else {
        detail_label.set_text("详情/版本面板：未选中素材");
    }
    while let Some(child) = versions_col.first_child() {
        versions_col.remove(&child);
    }
    for v in &s.biz.versions {
        versions_col.append(&gtk4::Label::new(Some(&format!(
            "v{} — {} — {}",
            v.version_no, v.status, v.change_type
        ))));
    }
}
pub fn build_main_page(
    app_state: &SharedApp,
    window: &gtk4::ApplicationWindow,
) -> (
    gtk4::Box,
    gtk4::Label,
    gtk4::Box,
    gtk4::Box,
    gtk4::Box,
    gtk4::Label,
    gtk4::Box,
) {
    let page = gtk4::Box::new(Orientation::Vertical, 10);
    page.set_margin_top(24);
    page.set_margin_bottom(24);
    page.set_margin_start(32);
    page.set_margin_end(32);

    let title = gtk4::Label::new(Some("hermitix-mist 素材管理"));
    title.add_css_class("title-1");
    title.set_halign(gtk4::Align::Start);
    page.append(&title);

    let conn_label = gtk4::Label::new(None);
    let session_label = gtk4::Label::new(None);
    let version_label = gtk4::Label::new(None);
    let health_label = gtk4::Label::new(None);
    for l in [&conn_label, &session_label, &version_label, &health_label] {
        l.set_halign(gtk4::Align::Start);
        page.append(l);
    }

    let status = gtk4::Label::new(Some("就绪"));
    status.set_halign(gtk4::Align::Start);
    page.append(&status);

    // 顶栏入口插槽（P9 系统管理入口 + 登出；H4：系统管理入口仅系统管理员登录后才有按钮）
    let admin_entry_slot = gtk4::Box::new(Orientation::Horizontal, 6);
    {
        // 登出（20 §4.2；Token 作废 + 服务端写 LOGOUT 审计）
        let btn_logout = gtk4::Button::with_label("登出");
        let st_logout = app_state.clone();
        let status_logout = status.clone();
        btn_logout.connect_clicked(move |_| {
            let result = {
                let mut s = st_logout.borrow_mut();
                s.do_logout();
                s.status_line.clone()
            };
            status_logout.set_text(&result);
        });
        admin_entry_slot.append(&btn_logout);

        // 设置（P7 视图：缓存上限/心跳间隔/并发数/默认服务地址/重名提醒开关）
        let btn_settings = gtk4::Button::with_label("设置");
        let st_settings = app_state.clone();
        let status_settings = status.clone();
        // window 是 &ApplicationWindow——外层 move 闭包不能捕获引用（生命周期不足）。
        // 在闭包外先取 gtk 对象值（(*window).clone() 而非 window.clone()：后者在 &T 上
        // 返回引用克隆，Rust 优先 impl Clone for &T）。
        let win_for_btn = (*window).clone();
        btn_settings.connect_clicked(move |_| {
            let cfg = { st_settings.borrow().config.clone() };
            // 内层闭包各自 clone（Fn 闭包多次调用时不可 move 外层捕获——E0507）
            let st2 = st_settings.clone();
            let status2 = status_settings.clone();
            let win2 = win_for_btn.clone();
            crate::settings::build_settings_dialog(&win2, &cfg, move |next: ClientConfig| {
                // 保存成功：把新配置回填到应用态（后续连接用新值）
                let mut s = st2.borrow_mut();
                s.config = next;
                s.status_line = "设置已保存".to_string();
                status2.set_text("设置已保存");
            });
        });
        admin_entry_slot.append(&btn_settings);

        // 修改本人口令（20 §4.3；此前仅有端点常量，无任何调用点）
        let btn_chpwd = gtk4::Button::with_label("修改口令");
        let st_chpwd = app_state.clone();
        let status_chpwd = status.clone();
        btn_chpwd.connect_clicked(move |_| {
            let (base, token, timeout_ms) = {
                let s = st_chpwd.borrow();
                let token = match &s.session {
                    SessionState::LoggedIn { token, .. } => Some(token.clone()),
                    _ => None,
                };
                (s.base_addr.clone(), token, s.config.timeout_ms)
            };
            match (base, token) {
                (Some(base), Some(token)) => {
                    match crate::api::ApiClient::new(base, timeout_ms) {
                        Ok(c) => crate::admin_dialogs::change_own_password_dialog(&c, &token),
                        Err(e) => status_chpwd.set_text(&format!("客户端构建失败：{:#}", e)),
                    }
                }
                _ => status_chpwd.set_text("修改口令前需先登录"),
            }
        });
        admin_entry_slot.append(&btn_chpwd);
    }
    page.append(&admin_entry_slot);

    // 项目切换器（动态按钮行）
    let projects_row = gtk4::Box::new(Orientation::Horizontal, 6);
    let projects_wrap = gtk4::Box::new(Orientation::Vertical, 4);
    let projects_title = gtk4::Label::new(Some("项目切换器"));
    projects_title.set_halign(gtk4::Align::Start);
    projects_wrap.append(&projects_title);
    projects_wrap.append(&projects_row);
    page.append(&projects_wrap);

    // 刷新项目按钮
    let btn_refresh_projects = gtk4::Button::with_label("刷新项目列表");
    {
        let status = status.clone();
        let st = app_state.clone();
        let projects_row = projects_row.clone();
        let conn_label = conn_label.clone();
        let session_label = session_label.clone();
        let version_label = version_label.clone();
        let health_label = health_label.clone();
        btn_refresh_projects.connect_clicked(move |_| {
            let mut s = st.borrow_mut();
            s.refresh_projects();
            let entries: Vec<(String, i64)> = s
                .biz
                .projects
                .iter()
                .map(|p| (format!("{} {}", p.id, p.name), p.id))
                .collect();
            let current = s.biz.current_project;
            let st2 = st.clone();
            rebuild_button_row(&projects_row, &entries, current, &st2, |s, id| s.select_project(id));
            status.set_text(&s.status_line);
            refresh_status_labels(&s, &conn_label, &session_label, &version_label, &health_label);
        });
    }

    // 素材列表（滚动区 + 动态按钮列）
    let assets_col = gtk4::Box::new(Orientation::Vertical, 4);
    let assets_title = gtk4::Label::new(Some("素材列表（分页/筛选）"));
    assets_title.set_halign(gtk4::Align::Start);
    let assets_scroll = gtk4::ScrolledWindow::builder()
        .hscrollbar_policy(PolicyType::Never)
        .vscrollbar_policy(PolicyType::Automatic)
        .min_content_height(220)
        .child(&assets_col)
        .build();
    page.append(&assets_title);
    page.append(&assets_scroll);

    // 详情/版本面板
    let detail_label = gtk4::Label::new(Some("详情/版本面板：未选中素材"));
    detail_label.set_halign(gtk4::Align::Start);
    page.append(&detail_label);
    let versions_col = gtk4::Box::new(Orientation::Vertical, 2);
    let versions_scroll = gtk4::ScrolledWindow::builder()
        .hscrollbar_policy(PolicyType::Never)
        .vscrollbar_policy(PolicyType::Automatic)
        .min_content_height(140)
        .child(&versions_col)
        .build();
    page.append(&versions_scroll);

    // 下载操作行（TASK-041：单文件当前版本 + 批量当前页 zip——详见 download_ui.rs）
    page.append(&crate::download_ui::build_download_row(app_state, &status));

    // 锁/审核操作位
    let actions_row = gtk4::Box::new(Orientation::Horizontal, 6);
    for (label, tag) in [("锁定", 1u8), ("解锁", 2u8), ("审核通过", 3u8), ("审核退回", 4u8)] {
        let btn = gtk4::Button::with_label(label);
        let st = app_state.clone();
        let versions_col = versions_col.clone();
        let assets_col = assets_col.clone();
        let detail_label = detail_label.clone();
        let status = status.clone();
        btn.connect_clicked(move |_| {
            let mut s = st.borrow_mut();
            match tag {
                1 => s.lock_selected(),
                2 => s.unlock_selected(),
                3 => s.review_selected(true),
                _ => s.review_selected(false),
            }
            status.set_text(&s.status_line);
            refresh_versions_widgets(&s, &versions_col, &detail_label);
            while let Some(child) = assets_col.first_child() {
                assets_col.remove(&child);
            }
            for a in &s.biz.assets {
                let selected = s.biz.selected_asset.as_ref().map(|x| x.id) == Some(a.id);
                let btn = gtk4::Button::with_label(&format!(
                    "{}{} — {} — {}B",
                    if selected { "▶ " } else { "" },
                    a.name, a.status, a.size
                ));
                let st2 = st.clone();
                let versions_col2 = versions_col.clone();
                let detail2 = detail_label.clone();
                let aid = a.id;
                btn.connect_clicked(move |_| {
                    let mut s2 = st2.borrow_mut();
                    s2.select_asset(aid);
                    refresh_versions_widgets(&s2, &versions_col2, &detail2);
                });
                assets_col.append(&btn);
            }
        });
        actions_row.append(&btn);
    }
    page.append(&actions_row);

    // ---- TASK-029：上传向导（FileChooser+进度条+传输队列） ----
    // TASK-047：上传向导已按主题拆至 upload_ui.rs（规则 22：ui.rs 一度 843 行超 800 上限）
    let (upload_page, _queue_col) = crate::upload_ui::build_upload_section(app_state, window, &status);
    page.append(&upload_page);
    // 刷新素材按钮（选项目后手动刷新）
    let btn_refresh_assets = gtk4::Button::with_label("刷新素材列表");
    {
        let st = app_state.clone();
        let versions_col = versions_col.clone();
        let detail_label = detail_label.clone();
        let assets_col = assets_col.clone();
        let status = status.clone();
        let conn_label = conn_label.clone();
        let session_label = session_label.clone();
        let version_label = version_label.clone();
        let health_label = health_label.clone();
        btn_refresh_assets.connect_clicked(move |_| {
            let mut s = st.borrow_mut();
            s.refresh_assets();
            status.set_text(&s.status_line);
            refresh_status_labels(&s, &conn_label, &session_label, &version_label, &health_label);
            while let Some(child) = assets_col.first_child() {
                assets_col.remove(&child);
            }
            for a in &s.biz.assets {
                let btn = gtk4::Button::with_label(&format!("{} — {} — {}B", a.name, a.status, a.size));
                let st2 = st.clone();
                let versions_col2 = versions_col.clone();
                let detail2 = detail_label.clone();
                let aid = a.id;
                btn.connect_clicked(move |_| {
                    let mut s2 = st2.borrow_mut();
                    s2.select_asset(aid);
                    refresh_versions_widgets(&s2, &versions_col2, &detail2);
                });
                assets_col.append(&btn);
            }
        });
    }
    page.append(&btn_refresh_assets);

    // 首帧渲染三标签（此前创建后从未 set_text，恒为空）
    {
        let s = app_state.borrow();
        refresh_status_labels(&s, &conn_label, &session_label, &version_label, &health_label);
    }

    (
        page,
        status,
        projects_row,
        assets_col,
        versions_col,
        detail_label,
        admin_entry_slot,
    )
}

