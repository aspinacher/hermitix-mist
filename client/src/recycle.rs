//! P10 回收站视图（16 §3.10 + 原型 端侧原型.html 视图 I）。
//!
//! <p>原型规格：列表项含 素材名 + 大类 + **删除人 · 删除时间 · 所属项目**；
//! 每行操作「恢复」与「彻底删除」（二次确认）；项目筛选（全局视图可见）+ 排序
//! （删除时间/名称/大小）；提示「软删除不释放名称」。
//!
//! <p>入口权限（端侧详设 §3.9 P10 行）：左栏「回收站」**项目管理员/系统管理员渲染**
//! ——普通成员不渲染入口。本模块只做 UI 与调用；入口判定在 ui.rs。

use crate::admin_api::ApiKeyListData;
use crate::recycle_api::{RecycleQuery, RecycleRow};
use crate::api::ApiClient;
use gtk4::prelude::*;
use gtk4::{Orientation, Stack};
use std::cell::RefCell;

/// P10 挂载上下文（登录成功后填充）。
#[derive(Debug, Clone, Default)]
pub struct RecycleContext {
    pub token: String,
    pub base_addr: String,
    /// 当前项目（项目级视图用；系统管理员全局视图为 None）。
    pub project_id: Option<i64>,
    pub timeout_ms: u64,
    /// 是否系统管理员（全局视图仅其可用）。
    pub is_sys_admin: bool,
    /// 是否可见入口（H4：项目管理员/系统管理员渲染——普通成员不渲染）。
    pub can_see: bool,
}

thread_local! {
    /// P10 挂载上下文（登录成功后填充）。
    static MOUNT_CTX: RefCell<Option<(Stack, RecycleContext, gtk4::Box)>> =
        const { RefCell::new(None) };
}

/// 注册 P10 挂载上下文（main.rs 启动时调用一次）。
pub fn register_mount_context(stack: Stack, ctx: RecycleContext, entry_slot: gtk4::Box) {
    MOUNT_CTX.with(|m| {
        m.borrow_mut().replace((stack, ctx, entry_slot));
    });
}

/// 更新 P10 挂载上下文（登录成功后填充 token/项目/角色）。
pub fn update_mount_context(ctx: RecycleContext) {
    MOUNT_CTX.with(|m| {
        if let Some(slot) = m.borrow_mut().as_mut() {
            slot.1 = ctx;
        }
    });
}

/// 登录成功后挂载 P10（main.rs 登录回调调用）。
///
/// H4 越权入口不渲染：普通成员直接返回——页面与入口按钮都不构造。
pub fn mount_on_login() {
    MOUNT_CTX.with(|m| {
        let borrowed = m.borrow();
        let Some((recycle_stack, ctx, slot)) = borrowed.as_ref() else {
            return;
        };
        if !ctx.can_see {
            return;
        }
        // 项目级视图：项目管理员带当前项目；系统管理员走全局视图（project_id=None）
        let view_project = if ctx.is_sys_admin {
            None
        } else {
            ctx.project_id
        };
        let page = build_recycle_page(
            ctx.base_addr.clone(),
            ctx.token.clone(),
            view_project,
            ctx.is_sys_admin,
            ctx.timeout_ms,
        );
        let root = page.root;
        page.status.set_text(if ctx.is_sys_admin {
            "回收站已加载（全局视图，仅系统管理员可见）"
        } else {
            "回收站已加载（项目级视图）"
        });
        recycle_stack.add_named(&root, Some("recycle"));

        let btn = gtk4::Button::with_label("回收站");
        let stack2 = recycle_stack.clone();
        btn.connect_clicked(move |_| {
            stack2.set_visible_child_name("recycle");
        });
        slot.append(&btn);
    });
}

/// 回收站页面（列表区 + 状态行）。
pub struct RecyclePage {
    /// 页面根容器。
    pub root: gtk4::Box,
    /// 状态行（最近一次操作结果）。
    pub status: gtk4::Label,
}

/// 构建回收站页面。
///
/// 参数：
/// - `base_addr`：服务端基址
/// - `token`：会话 token
/// - `project_id`：当前项目（项目级视图；系统管理员可传 None 用全局视图）
/// - `is_sys_admin`：是否系统管理员（全局视图仅其可用）
/// - `timeout_ms`：HTTP 超时
pub fn build_recycle_page(
    base_addr: String,
    token: String,
    project_id: Option<i64>,
    is_sys_admin: bool,
    timeout_ms: u64,
) -> RecyclePage {
    let root = gtk4::Box::new(Orientation::Vertical, 10);
    root.set_margin_top(24);
    root.set_margin_bottom(24);
    root.set_margin_start(32);
    root.set_margin_end(32);

    let title = gtk4::Label::new(Some("回收站"));
    title.add_css_class("title-1");
    title.set_halign(gtk4::Align::Start);
    root.append(&title);

    let scope_label = if is_sys_admin {
        "M6 S2 · 全局视图 · 恢复 / 彻底删除"
    } else {
        "M6 S2 · 项目级视图 · 恢复 / 彻底删除"
    };
    let scope = gtk4::Label::new(Some(scope_label));
    scope.set_halign(gtk4::Align::Start);
    root.append(&scope);

    // 排序选择（原型视图 I 排序项：删除时间/名称/大小）
    let sort_row = gtk4::Box::new(Orientation::Horizontal, 6);
    let sort_label = gtk4::Label::new(Some("排序"));
    sort_label.set_halign(gtk4::Align::Start);
    sort_row.append(&sort_label);
    let sort_combo = gtk4::ComboBoxText::new();
    sort_combo.append(Some("deleted_at"), "删除时间");
    sort_combo.append(Some("name"), "名称");
    sort_combo.append(Some("size"), "大小");
    sort_combo.set_active_id(Some("deleted_at"));
    sort_row.append(&sort_combo);
    root.append(&sort_row);

    let list_col = gtk4::Box::new(Orientation::Vertical, 6);

    let status = gtk4::Label::new(Some("就绪"));
    status.set_halign(gtk4::Align::Start);

    // 刷新按钮（列表初次加载 + 排序切换后刷新）
    let btn_refresh = gtk4::Button::with_label("刷新回收站");
    {
        let client = ApiClient::new(base_addr.clone(), timeout_ms).ok();
        let tok = token.clone();
        let col = list_col.clone();
        let st = status.clone();
        let combo = sort_combo.clone();
        let pid = project_id;
        btn_refresh.connect_clicked(move |_| {
            let sort = combo
                .active_id()
                .map(|s| s.to_string())
                .unwrap_or_else(|| "deleted_at".to_string());
            refresh_recycle(client.as_ref(), &tok, pid, &sort, &col, &st);
        });
    }
    root.append(&btn_refresh);
    root.append(&list_col);
    root.append(&status);

    // 首帧加载
    if let Ok(client) = ApiClient::new(base_addr, timeout_ms) {
        refresh_recycle(
            Some(&client),
            &token,
            project_id,
            "deleted_at",
            &list_col,
            &status,
        );
    }

    RecyclePage { root, status }
}

/// 拉取并渲染回收站列表。
fn refresh_recycle(
    client: Option<&ApiClient>,
    token: &str,
    project_id: Option<i64>,
    sort: &str,
    col: &gtk4::Box,
    status: &gtk4::Label,
) {
    let Some(client) = client else {
        status.set_text("HTTP 客户端构建失败");
        return;
    };
    let query = RecycleQuery {
        project_id,
        sort: Some(sort.to_string()),
        page: 1,
        size: 100,
    };
    match client.list_recycle(token, &query) {
        Ok(data) => {
            render_rows(client, token, project_id, &data.list, col, status);
            status.set_text(&format!(
                "共 {} 条（{} 视图）",
                data.total,
                if data.scope == "GLOBAL" {
                    "全局"
                } else {
                    "项目级"
                }
            ));
        }
        Err(e) => {
            set_rows(col, vec![format!("回收站加载失败：{}", e)]);
            status.set_text(&format!("加载失败：{}", e));
        }
    }
}

/// 渲染列表行（每行：信息 + 恢复 + 彻底删除）。
fn render_rows(
    client: &ApiClient,
    token: &str,
    project_id: Option<i64>,
    rows: &[RecycleRow],
    col: &gtk4::Box,
    status: &gtk4::Label,
) {
    while let Some(child) = col.first_child() {
        col.remove(&child);
    }
    if rows.is_empty() {
        let l = gtk4::Label::new(Some("（回收站为空）"));
        l.set_halign(gtk4::Align::Start);
        col.append(&l);
        return;
    }
    for row in rows {
        let line = gtk4::Box::new(Orientation::Horizontal, 8);

        let info = gtk4::Label::new(Some(&format!(
            "{} [{}] — 删除人：{} · {} · 所属项目：{}",
            row.name,
            row.r#type,
            row.deleted_by_name.clone().unwrap_or_else(|| "—".to_string()),
            row.deleted_at.clone().unwrap_or_else(|| "—".to_string()),
            row.project_name.clone().unwrap_or_else(|| "—".to_string())
        )));
        info.set_halign(gtk4::Align::Start);
        line.append(&info);

        // 恢复
        let c_restore = client.clone();
        let tok_restore = token.to_string();
        let pid_restore = project_id.unwrap_or(row.project_id.unwrap_or(0));
        let aid_restore = row.id;
        let col_restore = col.clone();
        let st_restore = status.clone();
        let btn_restore = gtk4::Button::with_label("恢复");
        btn_restore.connect_clicked(move |_| {
            match c_restore.restore_asset(&tok_restore, pid_restore, aid_restore) {
                Ok(()) => st_restore.set_text("已恢复（回收站元数据已清空）"),
                Err(e) => st_restore.set_text(&format!("恢复失败：{}", e)),
            }
            let _ = &col_restore;
        });
        line.append(&btn_restore);

        // 彻底删除（二次确认：确认对话框）
        let c_purge = client.clone();
        let tok_purge = token.to_string();
        let pid_purge = project_id.unwrap_or(row.project_id.unwrap_or(0));
        let aid_purge = row.id;
        let name_purge = row.name.clone();
        let st_purge = status.clone();
        let btn_purge = gtk4::Button::with_label("彻底删除");
        btn_purge.add_css_class("destructive-action");
        btn_purge.connect_clicked(move |_| {
            let c = c_purge.clone();
            let tok = tok_purge.clone();
            let st = st_purge.clone();
            let name = name_purge.clone();
            // 二次确认模态（原型 purgeAsk）
            let confirm = gtk4::MessageDialog::builder()
                .message_type(gtk4::MessageType::Warning)
                .text("彻底删除不可恢复")
                .secondary_text(&format!("确认永久删除「{}」？", name))
                .build();
            confirm.add_button("取消", gtk4::ResponseType::Cancel);
            confirm.add_button("确认删除", gtk4::ResponseType::Accept);
            confirm.connect_response(move |dlg, resp| {
                if resp == gtk4::ResponseType::Accept {
                    match c.purge_asset(&tok, pid_purge, aid_purge, true) {
                        Ok(()) => st.set_text("已彻底删除"),
                        Err(e) => st.set_text(&format!("彻底删除失败：{}", e)),
                    }
                }
                dlg.close();
            });
            confirm.show();
        });
        line.append(&btn_purge);

        col.append(&line);
    }
}

/// 设置数据区内容（单行提示）。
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

/// 占位引用（保持 import 显式——ApiKeyListData 供后续密钥视图复用）。
#[allow(dead_code)]
fn _unused(_: Option<ApiKeyListData>) {}
