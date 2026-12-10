//! P9 系统管理控制台·对话框（16 §3.9 视图 H 交互；由 admin.rs 拆出——页面与对话框分文件，控制单体文件体量）。
//!
//! 原型视图 H 的操作对话框：创建账户/重置口令/更新配置/创建游戏/签发密钥。
//! 全部为模态对话框：Apply 提交、Close 取消；错误就地显示在反馈行（不静默吞）。

use crate::admin_api::*;
use crate::api::ApiClient;
use crate::flows;
use gtk4::prelude::*;


/// 创建账户对话框（原型视图 H 账户管理「＋ 创建账户」）。
///
/// 交互：用户名 + 口令 + 显示名（全局角色固定 USER——系统管理员账户由种子机制建，
/// 不在 UI 开放创建，口令强度规则由服务端校验）。
pub fn create_user_dialog(client: &ApiClient, token: &str) {
    let dialog = gtk4::Dialog::builder()
        .title("创建账户")
        .modal(true)
        .build();
    let content = dialog.content_area();
    content.set_margin_top(12);
    content.set_margin_bottom(12);
    content.set_margin_start(12);
    content.set_margin_end(12);

    let entry_user = gtk4::Entry::new();
    entry_user.set_placeholder_text(Some("用户名（唯一）"));
    content.append(&gtk4::Label::new(Some("用户名")));
    content.append(&entry_user);

    let entry_display = gtk4::Entry::new();
    entry_display.set_placeholder_text(Some("显示名（缺省同用户名）"));
    content.append(&gtk4::Label::new(Some("显示名")));
    content.append(&entry_display);

    let entry_pass = gtk4::Entry::new();
    entry_pass.set_placeholder_text(Some("口令（服务端校验强度规则）"));
    entry_pass.set_visibility(false);
    content.append(&gtk4::Label::new(Some("口令")));
    content.append(&entry_pass);

    let feedback = gtk4::Label::new(Some(""));
    feedback.set_halign(gtk4::Align::Start);
    content.append(&feedback);

    let c = client.clone();
    let tok = token.to_string();
    let fb = feedback.clone();
    dialog.connect_response(move |dlg, resp| {
        if resp == gtk4::ResponseType::Apply {
            let req = CreateUserRequest {
                username: entry_user.text().to_string(),
                password: entry_pass.text().to_string(),
                display_name: Some(entry_display.text().to_string()),
                global_role: Some("USER".to_string()),
            };
            match c.create_admin_user(&tok, &req) {
                Ok(u) => fb.set_text(&format!("已创建账户 {}", u.username)),
                Err(e) => fb.set_text(&format!("创建失败：{}", e)),
            }
            return;
        }
        dlg.close();
    });
    dialog.show();
}
/// 重置口令对话框（原型视图 H 账户管理操作列「重置口令」；写审计）。
pub fn reset_password_dialog(client: &ApiClient, token: &str, user_id: i64) {
    let dialog = gtk4::Dialog::builder()
        .title("重置口令")
        .modal(true)
        .build();
    let content = dialog.content_area();
    content.set_margin_top(12);
    content.set_margin_bottom(12);
    content.set_margin_start(12);
    content.set_margin_end(12);

    let entry = gtk4::Entry::new();
    entry.set_placeholder_text(Some("新口令"));
    entry.set_visibility(false);
    content.append(&gtk4::Label::new(Some("新口令")));
    content.append(&entry);
    let feedback = gtk4::Label::new(Some(""));
    feedback.set_halign(gtk4::Align::Start);
    content.append(&feedback);

    let c = client.clone();
    let tok = token.to_string();
    let fb = feedback.clone();
    dialog.connect_response(move |dlg, resp| {
        if resp == gtk4::ResponseType::Apply {
            let req = UpdateUserRequest {
                display_name: None,
                status: None,
                new_password: Some(entry.text().to_string()),
            };
            match c.update_admin_user(&tok, user_id, &req) {
                Ok(u) => fb.set_text(&format!("已重置 {} 的口令", u.username)),
                Err(e) => fb.set_text(&format!("重置失败：{}", e)),
            }
            return;
        }
        dlg.close();
    });
    dialog.show();
}
/// 更新配置对话框（写审计 CFG_UPDATE；20 §5.1 PUT /api/v1/admin/configs/{key}）。
pub fn update_config_dialog(client: &ApiClient, token: &str, key: &str, current: &str) {
    let dialog = gtk4::Dialog::builder()
        .title("更新配置")
        .modal(true)
        .build();
    let content = dialog.content_area();
    content.set_margin_top(12);
    content.set_margin_bottom(12);
    content.set_margin_start(12);
    content.set_margin_end(12);

    let entry = gtk4::Entry::new();
    entry.set_text(current);
    content.append(&gtk4::Label::new(Some(&format!("新值（{}）", key))));
    content.append(&entry);
    let feedback = gtk4::Label::new(Some(""));
    feedback.set_halign(gtk4::Align::Start);
    content.append(&feedback);

    let c = client.clone();
    let tok = token.to_string();
    let key_owned = key.to_string();
    let fb = feedback.clone();
    dialog.connect_response(move |dlg, resp| {
        if resp == gtk4::ResponseType::Apply {
            let req = UpdateConfigRequest {
                value: entry.text().to_string(),
            };
            match c.update_admin_config(&tok, &key_owned, &req) {
                Ok(_) => fb.set_text("已更新（写审计）"),
                Err(e) => fb.set_text(&format!("更新失败：{}", e)),
            }
            return;
        }
        dlg.close();
    });
    dialog.show();
}
/// 创建游戏对话框（1:1 绑定项目；uk 碰撞即拒签）。
pub fn create_game_dialog(client: &ApiClient, token: &str, project_id: i64) {
    let dialog = gtk4::Dialog::builder()
        .title("创建游戏")
        .modal(true)
        .build();
    let content = dialog.content_area();
    content.set_margin_top(12);
    content.set_margin_bottom(12);
    content.set_margin_start(12);
    content.set_margin_end(12);

    let entry_code = gtk4::Entry::new();
    entry_code.set_placeholder_text(Some("游戏码（唯一）"));
    content.append(&gtk4::Label::new(Some("游戏码")));
    content.append(&entry_code);

    let entry_name = gtk4::Entry::new();
    entry_name.set_placeholder_text(Some("游戏名称"));
    content.append(&gtk4::Label::new(Some("名称")));
    content.append(&entry_name);

    let entry_remark = gtk4::Entry::new();
    entry_remark.set_placeholder_text(Some("备注（可选）"));
    content.append(&gtk4::Label::new(Some("备注")));
    content.append(&entry_remark);

    let feedback = gtk4::Label::new(Some(""));
    feedback.set_halign(gtk4::Align::Start);
    content.append(&feedback);

    let c = client.clone();
    let tok = token.to_string();
    let fb = feedback.clone();
    dialog.connect_response(move |dlg, resp| {
        if resp == gtk4::ResponseType::Apply {
            let remark = entry_remark.text().to_string();
            let req = CreateGameRequest {
                game_code: entry_code.text().to_string(),
                name: entry_name.text().to_string(),
                project_id,
                remark: if remark.is_empty() {
                    None
                } else {
                    Some(remark)
                },
            };
            match c.create_game(&tok, &req) {
                Ok(g) => fb.set_text(&format!("已创建游戏 {}", g.game_code)),
                Err(e) => fb.set_text(&format!("创建失败：{}", e)),
            }
            return;
        }
        dlg.close();
    });
    dialog.show();
}
/// 签发密钥对话框（明文仅此响应返回一次——须提示用户妥善保存）。
pub fn issue_key_dialog(client: &ApiClient, token: &str, game_id: i64) {
    let dialog = gtk4::Dialog::builder()
        .title("签发密钥")
        .modal(true)
        .build();
    let content = dialog.content_area();
    content.set_margin_top(12);
    content.set_margin_bottom(12);
    content.set_margin_start(12);
    content.set_margin_end(12);

    let feedback = gtk4::Label::new(Some(""));
    feedback.set_halign(gtk4::Align::Start);
    content.append(&feedback);

    let c = client.clone();
    let tok = token.to_string();
    let fb = feedback.clone();
    dialog.connect_response(move |dlg, resp| {
        if resp == gtk4::ResponseType::Apply {
            let req = IssueApiKeyRequest {
                remark: None,
                expire_at: None,
            };
            match c.issue_game_key(&tok, game_id, &req) {
                Ok(k) => {
                    let plain = k.api_key.clone().unwrap_or_default();
                    fb.set_text(&format!(
                        "新密钥（仅此一次，请保存）：\n{}\n前缀 {}",
                        plain, k.key_prefix
                    ));
                }
                Err(e) => fb.set_text(&format!("签发失败：{}", e)),
            }
            return;
        }
        dlg.close();
    });
    dialog.show();
}

/// 修改本人口令对话框（20 §4.3；旧口令校验通过后更新，并失效该用户其他会话）。
///
/// 属客户端基础能力——此前仅有端点常量，无任何调用点（登录后无处改口令）。
pub fn change_own_password_dialog(client: &ApiClient, token: &str) {
    let dialog = gtk4::Dialog::builder()
        .title("修改口令")
        .modal(true)
        .build();
    let content = dialog.content_area();
    content.set_margin_top(12);
    content.set_margin_bottom(12);
    content.set_margin_start(12);
    content.set_margin_end(12);

    let entry_old = gtk4::Entry::new();
    entry_old.set_placeholder_text(Some("当前口令"));
    entry_old.set_visibility(false);
    content.append(&gtk4::Label::new(Some("当前口令")));
    content.append(&entry_old);

    let entry_new = gtk4::Entry::new();
    entry_new.set_placeholder_text(Some("新口令（服务端校验强度规则）"));
    entry_new.set_visibility(false);
    content.append(&gtk4::Label::new(Some("新口令")));
    content.append(&entry_new);

    let feedback = gtk4::Label::new(Some(""));
    feedback.set_halign(gtk4::Align::Start);
    content.append(&feedback);

    let c = client.clone();
    let tok = token.to_string();
    let fb = feedback.clone();
    dialog.connect_response(move |dlg, resp| {
        if resp == gtk4::ResponseType::Apply {
            match flows::change_password(&c.base_url, c.timeout_ms, &tok, &entry_old.text(), &entry_new.text()) {
                Ok(()) => fb.set_text("口令已修改（其他会话已失效）"),
                Err(e) => fb.set_text(&format!("改密失败：{}", e)),
            }
            return;
        }
        dlg.close();
    });
    dialog.show();
}