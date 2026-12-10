//! P9 系统管理控制台（16 §3.9 视图 H 六标签页；原型 docs/原型设计/端侧原型.html 视图 H）。
//!
//! <p>六标签页（原型视图 H）：账户管理 / 审计日志 / 存储统计 / 系统配置 / 资产导出 / 游戏接入。
//!
//! <p>H4 越权入口不渲染：**本模块只由系统管理员进入**（入口按钮在 main.rs 按
//! `SessionState::is_sys_admin()` 条件渲染——非管理员根本不构造本页）。
//!
//! <p>本模块只做 UI 装配与数据拉取；请求体/响应结构见 admin_api.rs，
//! HTTP 方法见 api.rs 与 admin_api.rs。

use crate::admin_api::*;
use crate::admin_dialogs::*;
use crate::api::ApiClient;
use gtk4::prelude::*;
use gtk4::{Orientation, Stack};
use std::cell::RefCell;

/// P9 挂载所需的会话与业务上下文（由 main.rs 在登录成功后提供）。
///
/// 抽成独立结构而非直接引用 MistApp——admin 模块不依赖 main 的内部类型，
/// 保持模块边界清晰（端侧详设 §3.9：ui/pages/admin.rs 独立成页）。
#[derive(Clone, Default)]
pub struct AdminContext {
    /// 会话 token（登录成功后有值）。
    pub token: String,
    /// 服务端基址。
    pub base_addr: String,
    /// 当前项目（导出与游戏创建需项目上下文）。
    pub project_id: i64,
    /// HTTP 超时。
    pub timeout_ms: u64,
    /// 是否系统管理员（H4：仅管理员可见入口）。
    pub is_sys_admin: bool,
}

thread_local! {
    /// P9 挂载上下文（登录成功后填充）。
    static MOUNT_CTX: RefCell<Option<(Stack, AdminContext, gtk4::Box)>> =
        const { RefCell::new(None) };
}

/// 注册 P9 挂载上下文（main.rs 启动时调用一次）。
pub fn register_mount_context(stack: Stack, ctx: AdminContext, entry_slot: gtk4::Box) {
    MOUNT_CTX.with(|m| {
        m.borrow_mut().replace((stack, ctx, entry_slot));
    });
}

/// 更新 P9 挂载上下文（登录成功后填充 token/项目/角色）。
pub fn update_mount_context(ctx: AdminContext) {
    MOUNT_CTX.with(|m| {
        if let Some(slot) = m.borrow_mut().as_mut() {
            slot.1 = ctx;
        }
    });
}

/// 登录成功后挂载 P9（main.rs 登录回调调用）。
///
/// H4 越权入口不渲染：非系统管理员直接返回——页面与入口按钮都不构造。
///
/// 栈与入口插槽来自 MOUNT_CTX（main.rs 启动时注册）——故本函数无需参数。
pub fn mount_on_login() {
    MOUNT_CTX.with(|m| {
        let borrowed = m.borrow();
        let Some((admin_stack, ctx, slot)) = borrowed.as_ref() else {
            return;
        };
        if !ctx.is_sys_admin {
            return;
        }
        let page = build_admin_page(
            ctx.base_addr.clone(),
            ctx.token.clone(),
            ctx.project_id,
            ctx.timeout_ms,
        );
        let page_stack = page.stack.clone();
        let root = page.root;
        // 状态行反映挂载结果（各标签页的数据区独立渲染自身错误）
        page.status.set_text("系统管理已加载（仅系统管理员可见）");
        admin_stack.add_named(&root, Some("admin"));

        let btn = gtk4::Button::with_label("系统管理");
        btn.add_css_class("suggested-action");
        let stack2 = admin_stack.clone();
        let page_stack2 = page_stack.clone();
        btn.connect_clicked(move |_| {
            // 每次进入回到首标签页（账户管理）——避免残留上次浏览的标签
            select_tab(&page_stack2, TAB_USERS);
            stack2.set_visible_child_name("admin");
        });
        slot.append(&btn);
    });
}

/// P9 标签页标识（与原型视图 H 的 data-t 值对应）。
pub const TAB_USERS: &str = "users";
pub const TAB_AUDIT: &str = "audit";
pub const TAB_STATS: &str = "stats";
pub const TAB_CONFIGS: &str = "configs";
pub const TAB_EXPORTS: &str = "exports";
pub const TAB_GAMES: &str = "games";

/// 标签页清单（顺序即原型视图 H 顺序；标题为中文标签）。
pub const TABS: [(&str, &str); 6] = [
    (TAB_USERS, "账户管理"),
    (TAB_AUDIT, "审计日志"),
    (TAB_STATS, "存储统计"),
    (TAB_CONFIGS, "系统配置"),
    (TAB_EXPORTS, "资产导出"),
    (TAB_GAMES, "游戏接入"),
];

/// P9 页面构建产物（供 main.rs 挂栈）。
pub struct AdminPage {
    /// 页面根容器。
    pub root: gtk4::Box,
    /// 标签页内容栈（切换用——main.rs 可切换到指定标签页）。
    pub stack: Stack,
    /// 页面状态行（最近一次操作结果）。
    pub status: gtk4::Label,
}

/// P9 标签页切换（供 main.rs 的入口按钮直接定位到某标签页）。
pub fn select_tab(stack: &Stack, tab: &str) {
    stack.set_visible_child_name(tab);
}

/// 构建 P9 系统管理控制台页面。
pub fn build_admin_page(
    base_addr: String,
    token: String,
    project_id: i64,
    timeout_ms: u64,
) -> AdminPage {
    let root = gtk4::Box::new(Orientation::Vertical, 10);
    root.set_margin_top(24);
    root.set_margin_bottom(24);
    root.set_margin_start(32);
    root.set_margin_end(32);

    let title = gtk4::Label::new(Some("系统管理"));
    title.add_css_class("title-1");
    title.set_halign(gtk4::Align::Start);
    root.append(&title);

    let note = gtk4::Label::new(Some(
        "M6 + M1 F1.2 · 仅系统管理员（越权入口不渲染）",
    ));
    note.set_halign(gtk4::Align::Start);
    root.append(&note);

    let tab_bar = gtk4::Box::new(Orientation::Horizontal, 6);
    let stack = Stack::new();
    let mut first = true;
    for (key, label) in TABS {
        let btn = gtk4::Button::with_label(label);
        let stack_clone = stack.clone();
        let key_owned = key.to_string();
        btn.connect_clicked(move |_| {
            stack_clone.set_visible_child_name(&key_owned);
        });
        tab_bar.append(&btn);

        let pane = build_tab_pane(&base_addr, &token, project_id, timeout_ms, key);
        stack.add_named(&pane, Some(key));
        if first {
            stack.set_visible_child_name(key);
            first = false;
        }
    }
    root.append(&tab_bar);
    root.append(&stack);

    let status = gtk4::Label::new(Some("就绪"));
    status.set_halign(gtk4::Align::Start);
    root.append(&status);

    AdminPage { root, stack, status }
}

/// 单个标签页内容（说明 + 操作按钮 + 数据区）。
fn build_tab_pane(
    base_addr: &str,
    token: &str,
    project_id: i64,
    timeout_ms: u64,
    tab: &str,
) -> gtk4::Box {
    let pane = gtk4::Box::new(Orientation::Vertical, 8);
    let data_col = gtk4::Box::new(Orientation::Vertical, 4);

    let client = match ApiClient::new(base_addr.to_string(), timeout_ms) {
        Ok(c) => c,
        Err(e) => {
            let err = gtk4::Label::new(Some(&format!("HTTP 客户端构建失败：{:#}", e)));
            err.set_halign(gtk4::Align::Start);
            pane.append(&err);
            return pane;
        }
    };

    match tab {
        TAB_USERS => {
            pane.append(&gtk4::Label::new(Some(
                "账户列表（无物理删除，统一用禁用；创建/编辑/禁用/重置口令均写审计）",
            )));
            // 操作区（原型视图 H 账户管理表的操作列）
            let ops = gtk4::Box::new(Orientation::Horizontal, 6);
            let c_create = client.clone();
            let tok_create = token.to_string();
            let btn_create = gtk4::Button::with_label("＋ 创建账户");
            btn_create.connect_clicked(move |_| {
                create_user_dialog(&c_create, &tok_create);
            });
            ops.append(&btn_create);
            let c_refresh = client.clone();
            let tok_refresh = token.to_string();
            let btn_refresh = gtk4::Button::with_label("刷新账户列表");
            let col_users = data_col.clone();
            btn_refresh.connect_clicked(move |_| {
                render_users(&c_refresh, &tok_refresh, &col_users);
            });
            ops.append(&btn_refresh);
            pane.append(&ops);
            render_users(&client, token, &data_col);
        }
        TAB_AUDIT => {
            pane.append(&gtk4::Label::new(Some(
                "审计日志（按项目/用户/动作/时间窗筛选；只增不改）",
            )));
            let btn = gtk4::Button::with_label("刷新审计日志");
            let c = client.clone();
            let tok = token.to_string();
            let col = data_col.clone();
            btn.connect_clicked(move |_| {
                render_audit(&c, &tok, &col);
            });
            pane.append(&btn);
            render_audit(&client, token, &data_col);
        }
        TAB_STATS => {
            pane.append(&gtk4::Label::new(Some(
                "存储统计（去重节省量=逻辑总量−物理占用）",
            )));
            let btn = gtk4::Button::with_label("刷新存储统计");
            let c = client.clone();
            let tok = token.to_string();
            let col = data_col.clone();
            btn.connect_clicked(move |_| {
                render_stats(&c, &tok, &col);
            });
            pane.append(&btn);
            render_stats(&client, token, &data_col);
        }
        TAB_CONFIGS => {
            pane.append(&gtk4::Label::new(Some(
                "系统配置（只览信息；更新写审计）",
            )));
            let btn = gtk4::Button::with_label("刷新配置列表");
            let c = client.clone();
            let tok = token.to_string();
            let col = data_col.clone();
            btn.connect_clicked(move |_| {
                render_configs(&c, &tok, &col);
            });
            pane.append(&btn);
            render_configs(&client, token, &data_col);
        }
        TAB_EXPORTS => {
            pane.append(&gtk4::Label::new(Some(
                "资产导出（三视图；模板缺失显式失败；授权台账限管理员）",
            )));
            let btn = gtk4::Button::with_label("发起导出（资产清单视图）");
            let c = client.clone();
            let tok = token.to_string();
            let pid = project_id;
            let col = data_col.clone();
            btn.connect_clicked(move |_| {
                render_export(&c, &tok, pid, &col);
            });
            pane.append(&btn);
            let btn2 = gtk4::Button::with_label("查询导出任务（按任务号）");
            let c2 = client.clone();
            let tok2 = token.to_string();
            let col2 = data_col.clone();
            btn2.connect_clicked(move |_| {
                render_export_task_by_id(&c2, &tok2, &col2);
            });
            pane.append(&btn2);
            // 下载产物（20 §5.1 GET /api/v1/admin/exports/{taskId}/file）——
            // 此前只显示服务器本地路径，用户取不到文件（功能只做了一半）
            let btn_dl = gtk4::Button::with_label("下载导出产物");
            let c3 = client.clone();
            let tok3 = token.to_string();
            let col3 = data_col.clone();
            btn_dl.connect_clicked(move |_| {
                render_export_download(&c3, &tok3, &col3);
            });
            pane.append(&btn_dl);
            render_export_task_by_id(&client, token, &data_col);
        }
        TAB_GAMES => {
            // 密钥列表独立容器（点击「密钥列表」后在此渲染，不覆盖游戏列表）
            let keys_col = gtk4::Box::new(Orientation::Vertical, 4);
            pane.append(&gtk4::Label::new(Some(
                "游戏接入（明文密钥仅创建/轮换响应返回一次；停用即阻断全部密钥链路）",
            )));
            let ops = gtk4::Box::new(Orientation::Horizontal, 6);
            let c_refresh = client.clone();
            let tok_refresh = token.to_string();
            let btn_refresh = gtk4::Button::with_label("刷新游戏列表");
            let col_games = data_col.clone();
            let keys_col_btn = keys_col.clone();
            btn_refresh.connect_clicked(move |_| {
                render_games(&c_refresh, &tok_refresh, &col_games, &keys_col_btn);
            });
            ops.append(&btn_refresh);
            let c_create = client.clone();
            let tok_create = token.to_string();
            let pid_create = project_id;
            let btn_create = gtk4::Button::with_label("＋ 创建游戏");
            btn_create.connect_clicked(move |_| {
                create_game_dialog(&c_create, &tok_create, pid_create);
            });
            ops.append(&btn_create);
            pane.append(&ops);
            render_games(&client, token, &data_col, &keys_col);
        }
        _ => {}
    }
    pane.append(&data_col);
    pane
}


/// 清空并填充数据区。
fn set_rows(col: &gtk4::Box, rows: Vec<String>) {
    while let Some(child) = col.first_child() {
        col.remove(&child);
    }
    for r in rows {
        let l = gtk4::Label::new(Some(&r));
        l.set_halign(gtk4::Align::Start);
        col.append(&l);
    }
}

/// 账户管理标签页渲染。
///
/// 操作列（原型视图 H）：禁用/启用（双向状态）、重置口令——无物理删除（M1 §3）。
fn render_users(client: &ApiClient, token: &str, col: &gtk4::Box) {
    match client.list_admin_users(token, None, 1, 50) {
        Ok(data) => {
            while let Some(child) = col.first_child() {
                col.remove(&child);
            }
            for u in &data.list {
                let row = gtk4::Box::new(Orientation::Horizontal, 6);
                let label = gtk4::Label::new(Some(&format!(
                    "{} — {} — {} — {}",
                    u.username,
                    u.display_name.clone().unwrap_or_default(),
                    u.global_role,
                    u.status
                )));
                label.set_halign(gtk4::Align::Start);
                row.append(&label);

                // 禁用/启用（双向状态；仅系统管理员触发）
                let target_status = if u.status == "ACTIVE" {
                    "DISABLED"
                } else {
                    "ACTIVE"
                };
                let action_label = if target_status == "DISABLED" {
                    "禁用"
                } else {
                    "启用"
                };
                let c_toggle = client.clone();
                let tok_toggle = token.to_string();
                let uid = u.id;
                let btn_toggle = gtk4::Button::with_label(action_label);
                btn_toggle.connect_clicked(move |_| {
                    let req = UpdateUserRequest {
                        display_name: None,
                        status: Some(target_status.to_string()),
                        new_password: None,
                    };
                    let _ = c_toggle.update_admin_user(&tok_toggle, uid, &req);
                });
                row.append(&btn_toggle);

                // 重置口令（写审计）
                let c_reset = client.clone();
                let tok_reset = token.to_string();
                let uid2 = u.id;
                let btn_reset = gtk4::Button::with_label("重置口令");
                btn_reset.connect_clicked(move |_| {
                    reset_password_dialog(&c_reset, &tok_reset, uid2);
                });
                row.append(&btn_reset);

                col.append(&row);
            }
            if data.list.is_empty() {
                let l = gtk4::Label::new(Some("（无账户）"));
                l.set_halign(gtk4::Align::Start);
                col.append(&l);
            }
            let total = gtk4::Label::new(Some(&format!("共 {} 个账户", data.total)));
            total.set_halign(gtk4::Align::Start);
            col.append(&total);
        }
        Err(e) => set_rows(col, vec![format!("账户列表加载失败：{}", e)]),
    }
}


/// 审计日志标签页渲染。
fn render_audit(client: &ApiClient, token: &str, col: &gtk4::Box) {
    match client.audit_logs(token, 1, 50, None) {
        Ok(data) => {
            let mut rows = Vec::new();
            for l in &data.list {
                rows.push(format!(
                    "{} — {} — {} {} — 项目 {:?} — {}",
                    l.created_at.clone().unwrap_or_default(),
                    l.action,
                    l.target_type.clone().unwrap_or_default(),
                    l.target_id.map(|v| v.to_string()).unwrap_or_default(),
                    l.project_id,
                    l.detail_json.clone().unwrap_or_default()
                ));
            }
            if rows.is_empty() {
                rows.push("（无审计记录）".to_string());
            }
            rows.push(format!("共 {} 条", data.total));
            set_rows(col, rows);
        }
        Err(e) => set_rows(col, vec![format!("审计日志加载失败：{}", e)]),
    }
}

/// 存储统计标签页渲染。
fn render_stats(client: &ApiClient, token: &str, col: &gtk4::Box) {
    match client.storage_stats(token, None) {
        Ok(data) => {
            let c = &data.capacity;
            let mut rows = vec![
                format!(
                    "逻辑总量 {} B / 物理占用 {} B / 去重节省量 {} B",
                    c.logical_total_bytes, c.physical_bytes, c.dedup_saved_bytes
                ),
                format!("素材 {} 个 / 版本 {} 个", c.asset_count, c.version_count),
                "—— 项目占用 Top ——".to_string(),
            ];
            for p in &data.top_projects {
                rows.push(format!(
                    "{}（{}）— {} B / {} 素材",
                    p.project_name.clone().unwrap_or_default(),
                    p.project_id.map(|v| v.to_string()).unwrap_or_default(),
                    p.logical_bytes,
                    p.asset_count
                ));
            }
            rows.push("—— 类型分布 ——".to_string());
            for t in &data.type_distribution {
                rows.push(format!(
                    "{} — {} 素材 / {} B",
                    t.r#type, t.asset_count, t.current_bytes
                ));
            }
            set_rows(col, rows);
        }
        Err(e) => set_rows(col, vec![format!("存储统计加载失败：{}", e)]),
    }
}

/// 系统配置标签页渲染。
///
/// 每行含「更新」按钮（写审计 CFG_UPDATE；原型视图 H 系统配置标签页）。
fn render_configs(client: &ApiClient, token: &str, col: &gtk4::Box) {
    match client.list_admin_configs(token, 1, 100) {
        Ok(data) => {
            while let Some(child) = col.first_child() {
                col.remove(&child);
            }
            for c in &data.list {
                let row = gtk4::Box::new(Orientation::Horizontal, 6);
                let label = gtk4::Label::new(Some(&format!(
                    "{} = {} — {}",
                    c.key,
                    c.value,
                    c.description.clone().unwrap_or_default()
                )));
                label.set_halign(gtk4::Align::Start);
                row.append(&label);

                let c_update = client.clone();
                let tok_update = token.to_string();
                let key = c.key.clone();
                let current = c.value.clone();
                let btn = gtk4::Button::with_label("更新");
                btn.connect_clicked(move |_| {
                    update_config_dialog(&c_update, &tok_update, &key, &current);
                });
                row.append(&btn);

                col.append(&row);
            }
            if data.list.is_empty() {
                let l = gtk4::Label::new(Some("（无配置）"));
                l.set_halign(gtk4::Align::Start);
                col.append(&l);
            }
        }
        Err(e) => set_rows(col, vec![format!("配置列表加载失败：{}", e)]),
    }
}


/// 资产导出标签页：发起导出（资产清单视图）。
fn render_export(client: &ApiClient, token: &str, project_id: i64, col: &gtk4::Box) {
    let req = ExportRequest {
        view: "ASSETS".to_string(),
        template_key: Some("export.template.assets".to_string()),
        optional_columns: None,
    };
    match client.create_export(token, project_id, &req) {
        Ok(task) => {
            LAST_EXPORT_TASK_ID.with(|v| v.set(Some(task.task_id)));
            set_rows(
                col,
                vec![format!(
                    "导出任务 #{} 已入队（视图 {}，状态 {}，进度 {}%）——状态可刷新，完成后下载产物",
                    task.task_id,
                    task.view_type,
                    task.status,
                    task.progress
                )],
            )
        }
        Err(e) => set_rows(col, vec![format!("导出发起失败：{}", e)]),
    }
}

/// 资产导出标签页：下载导出产物到本地（20 §5.1 GET /api/v1/admin/exports/{taskId}/file）。
///
/// <p>落盘位置：用户下载目录（dirs::download_dir）下的 hermitix-export-<taskId>.csv。
/// 服务端产物路径对客户端不可见（容器内路径），故必须经 HTTP 取回。
fn render_export_download(client: &ApiClient, token: &str, col: &gtk4::Box) {
    let task_id = LAST_EXPORT_TASK_ID.with(|v| v.get());
    let Some(task_id) = task_id else {
        set_rows(col, vec!["尚无导出任务：请先发起导出".to_string()]);
        return;
    };
    match client.download_export(token, task_id) {
        Ok(bytes) => {
            let Some(dir) = dirs::download_dir() else {
                set_rows(col, vec!["无法解析下载目录：请检查系统配置".to_string()]);
                return;
            };
            let path = dir.join(format!("hermitix-export-{}.csv", task_id));
            match std::fs::write(&path, &bytes) {
                Ok(()) => set_rows(
                    col,
                    vec![format!(
                        "导出产物已下载（{} 字节）→ {}",
                        bytes.len(),
                        path.display()
                    )],
                ),
                Err(e) => set_rows(col, vec![format!("导出产物落盘失败：{}", e)]),
            }
        }
        Err(e) => set_rows(col, vec![format!("导出产物下载失败：{}", e)]),
    }
}

/// 资产导出标签页：按任务号查询导出任务状态（任务化——下载队列体验）。
///
/// 注：契约 §5.1 导出族只有「创建」与「按 taskId 查状态」两个端点，无列表端点——
/// 故此处按 taskId 查询，不虚构列表端点（20 §5.1 端点集合为准）。
fn render_export_task_by_id(client: &ApiClient, token: &str, col: &gtk4::Box) {
    let task_id = LAST_EXPORT_TASK_ID.with(|v| v.get());
    match task_id {
        Some(id) => match client.export_status(token, id) {
            Ok(t) => set_rows(
                col,
                vec![format!(
                    "#{} — {} — {} — 进度 {}%{} — {} 行 — 产物 {}",
                    t.task_id,
                    t.view_type,
                    t.status,
                    t.progress,
                    match &t.progress_note {
                        Some(n) => format!("（{}）", n),
                        None => String::new(),
                    },
                    t.row_count,
                    t.file_path.clone().unwrap_or_default()
                )],
            ),
            Err(e) => set_rows(col, vec![format!("导出任务查询失败：{}", e)]),
        },
        None => set_rows(
            col,
            vec!["尚未发起导出（发起后可用任务号查询状态）".to_string()],
        ),
    }
}

thread_local! {
    /// 最近一次导出任务号（GUI 刷新回调在主线程读取）。
    static LAST_EXPORT_TASK_ID: std::cell::Cell<Option<i64>> = const { std::cell::Cell::new(None) };
}

/// 游戏接入标签页渲染。
///
/// 操作列（原型视图 H）：签发密钥 / 轮换 / 吊销——明文仅签发与轮换响应返回一次。
fn render_games(client: &ApiClient, token: &str, col: &gtk4::Box, keys_col: &gtk4::Box) {
    match client.list_games(token) {
        Ok(data) => {
            while let Some(child) = col.first_child() {
                col.remove(&child);
            }
            for g in &data.list {
                let row = gtk4::Box::new(Orientation::Horizontal, 6);
                let label = gtk4::Label::new(Some(&format!(
                    "{}（{}）— {} — 项目 {} — 密钥 {} 个",
                    g.name,
                    g.game_code,
                    g.status,
                    g.project_id.map(|v| v.to_string()).unwrap_or_default(),
                    g.api_key_count
                )));
                label.set_halign(gtk4::Align::Start);
                row.append(&label);

                // 签发密钥（明文仅此响应返回一次）
                let c_issue = client.clone();
                let tok_issue = token.to_string();
                let gid = g.id;
                let btn_issue = gtk4::Button::with_label("签发密钥");
                btn_issue.connect_clicked(move |_| {
                    issue_key_dialog(&c_issue, &tok_issue, gid);
                });
                row.append(&btn_issue);

                // 查看密钥列表（前缀/状态/过期/最后使用；明文不回显）
                let c_keys = client.clone();
                let tok_keys = token.to_string();
                let gid2 = g.id;
                let btn_keys = gtk4::Button::with_label("密钥列表");
                let col_keys = keys_col.clone();
                btn_keys.connect_clicked(move |_| {
                    render_game_keys(&c_keys, &tok_keys, gid2, &col_keys);
                });
                row.append(&btn_keys);

                col.append(&row);
            }
            if data.list.is_empty() {
                let l = gtk4::Label::new(Some("（无游戏）"));
                l.set_halign(gtk4::Align::Start);
                col.append(&l);
            }
        }
        Err(e) => set_rows(col, vec![format!("游戏列表加载失败：{}", e)]),
    }
}



/// 渲染某游戏的密钥列表（前缀/状态/过期/最后使用；明文不回显）。
///
/// 每行含「轮换」与「吊销」按钮（原型视图 H 游戏接入表操作列）——
/// 轮换/吊销写审计且即时生效。
fn render_game_keys(client: &ApiClient, token: &str, game_id: i64, col: &gtk4::Box) {
    match client.list_game_keys(token, game_id) {
        Ok(data) => {
            while let Some(child) = col.first_child() {
                col.remove(&child);
            }
            for k in &data.list {
                let row = gtk4::Box::new(Orientation::Horizontal, 6);
                let label = gtk4::Label::new(Some(&format!(
                    "{} — {} — 到期 {} — 最后使用 {}",
                    k.key_prefix,
                    k.status,
                    k.expire_at.clone().unwrap_or_default(),
                    k.last_used_at.clone().unwrap_or_default()
                )));
                label.set_halign(gtk4::Align::Start);
                row.append(&label);

                // 轮换（旧密钥即时吊销 + 新签；新明文仅此一次）
                let c_rot = client.clone();
                let tok_rot = token.to_string();
                let kid = k.key_id;
                let btn_rot = gtk4::Button::with_label("轮换");
                btn_rot.connect_clicked(move |_| {
                    match c_rot.rotate_game_key(&tok_rot, kid) {
                        Ok(r) => {
                            let plain = r.api_key.clone().unwrap_or_default();
                            let msg = gtk4::MessageDialog::builder()
                                .message_type(gtk4::MessageType::Info)
                                .text("新密钥（仅此一次，请妥善保存）")
                                .secondary_text(&plain)
                                .build();
                            msg.show();
                        }
                        Err(e) => {
                            let msg = gtk4::MessageDialog::builder()
                                .message_type(gtk4::MessageType::Error)
                                .text("轮换失败")
                                .secondary_text(&format!("{}", e))
                                .build();
                            msg.show();
                        }
                    }
                });
                row.append(&btn_rot);

                // 吊销（即时生效；下次调用即 1004 拒绝）
                let c_rev = client.clone();
                let tok_rev = token.to_string();
                let kid2 = k.key_id;
                let btn_rev = gtk4::Button::with_label("吊销");
                btn_rev.connect_clicked(move |_| {
                    let _ = c_rev.revoke_game_key(&tok_rev, kid2);
                });
                row.append(&btn_rev);

                col.append(&row);
            }
            if data.list.is_empty() {
                let l = gtk4::Label::new(Some("（该游戏无密钥）"));
                l.set_halign(gtk4::Align::Start);
                col.append(&l);
            }
        }
        Err(e) => set_rows(col, vec![format!("密钥列表加载失败：{}", e)]),
    }
}
