//! 客户端设置与手输连接（16 §3.9 P7 设置视图 / P1 连接页手动输入态）。
//!
//! <p>P7 设置五项（端侧详设 §3.9 P7 行 + 走查清单 9）：缓存上限 / 心跳间隔 / 并发数 /
//! **默认服务地址**（原型实称）/ 上传前重名提醒开关。
//!
//! <p>P1 手动输入态（端侧详设 §3.9 态 3）：地址 + 端口输入；「连接」失败 → 行内错误 +
//! **停留本界面**（不静默退出）；14 §2.1 硬口径「三者均失败 → 显式报错并停留手输界面」。

use crate::config::{ClientConfig, ConfigPatch};
use gtk4::prelude::*;
use gtk4::Orientation;

/// P7 设置对话框（模态；五项分组 + 保存）。
///
/// 返回 true 表示用户点了「保存」（配置已落盘）。
pub fn build_settings_dialog<F>(parent: &gtk4::ApplicationWindow, cfg: &ClientConfig, on_saved: F) where
    F: Fn(ClientConfig) + 'static + 
    {
    let dialog = gtk4::Dialog::builder()
        .title("设置")
        .modal(true)
        .transient_for(parent)
        .build();
    let content = dialog.content_area();
    content.set_margin_top(12);
    content.set_margin_bottom(12);
    content.set_margin_start(12);
    content.set_margin_end(12);

    // —— 默认服务地址（状态机末位）——
    content.append(&gtk4::Label::new(Some("默认服务地址")));
    let addr_row = gtk4::Box::new(Orientation::Horizontal, 6);
    let entry_host = gtk4::Entry::new();
    entry_host.set_text(&cfg.default_host);
    entry_host.set_placeholder_text(Some("主机"));
    let entry_port = gtk4::Entry::new();
    entry_port.set_text(&cfg.default_port.to_string());
    entry_port.set_placeholder_text(Some("端口"));
    addr_row.append(&entry_host);
    addr_row.append(&entry_port);
    content.append(&addr_row);

    // —— 手动指定地址（状态机次位）——
    content.append(&gtk4::Label::new(Some("手动指定地址（发现失败时使用）")));
    let manual_row = gtk4::Box::new(Orientation::Horizontal, 6);
    let entry_manual_host = gtk4::Entry::new();
    entry_manual_host.set_text(&cfg.manual_host);
    let entry_manual_port = gtk4::Entry::new();
    entry_manual_port.set_text(&cfg.manual_port.to_string());
    manual_row.append(&entry_manual_host);
    manual_row.append(&entry_manual_port);
    content.append(&manual_row);

    // —— 缓存上限（MB）——
    content.append(&gtk4::Label::new(Some("缓存上限（MB）")));
    let entry_cache = gtk4::Entry::new();
    entry_cache.set_text(&cfg.cache_limit_mb.to_string());
    content.append(&entry_cache);

    // —— 心跳间隔（秒）——
    content.append(&gtk4::Label::new(Some("心跳间隔（秒）")));
    let entry_hb = gtk4::Entry::new();
    entry_hb.set_text(&cfg.heartbeat_interval_sec.to_string());
    content.append(&entry_hb);

    // —— 并发数 ——
    content.append(&gtk4::Label::new(Some("并发数")));
    let entry_conc = gtk4::Entry::new();
    entry_conc.set_text(&cfg.max_concurrency.to_string());
    content.append(&entry_conc);

    // —— 上传前重名提醒开关 ——
    let chk_dup = gtk4::CheckButton::with_label("上传前重名提醒");
    chk_dup.set_active(cfg.duplicate_name_warning_enabled);
    content.append(&chk_dup);

    // —— mDNS 自动发现开关 ——
    let chk_disc = gtk4::CheckButton::with_label("启用 mDNS 自动发现");
    chk_disc.set_active(cfg.discovery_enabled);
    content.append(&chk_disc);

    let feedback = gtk4::Label::new(Some(""));
    feedback.set_halign(gtk4::Align::Start);
    content.append(&feedback);

    let cfg_clone = cfg.clone();
    let fb = feedback.clone();
    dialog.connect_response(move |dlg, resp| {
        if resp == gtk4::ResponseType::Apply {
            // 数值字段解析失败 → 行内错误 + 不关闭（不静默丢设置）
            let cache = match entry_cache.text().parse::<u64>() {
                Ok(v) => v,
                Err(_) => {
                    fb.set_text("缓存上限必须是正整数");
                    return;
                }
            };
            let hb = match entry_hb.text().parse::<u64>() {
                Ok(v) => v,
                Err(_) => {
                    fb.set_text("心跳间隔必须是正整数");
                    return;
                }
            };
            let conc = match entry_conc.text().parse::<u32>() {
                Ok(v) => v,
                Err(_) => {
                    fb.set_text("并发数必须是正整数");
                    return;
                }
            };
            let dport = match entry_port.text().parse::<u16>() {
                Ok(v) => v,
                Err(_) => {
                    fb.set_text("端口必须是 0~65535 的整数");
                    return;
                }
            };
            let mport = match entry_manual_port.text().parse::<u16>() {
                Ok(v) => v,
                Err(_) => {
                    fb.set_text("端口必须是 0~65535 的整数");
                    return;
                }
            };
            // 以当前配置为补丁基线（from_config），只覆盖设置界面改动的字段
            let base_patch = ConfigPatch::from_config(&cfg_clone);
            let patch = ConfigPatch {
                manual_host: entry_manual_host.text().to_string(),
                manual_port: mport,
                default_host: entry_host.text().to_string(),
                default_port: dport,
                discovery_enabled: chk_disc.is_active(),
                timeout_ms: base_patch.timeout_ms,
                cache_limit_mb: cache,
                heartbeat_interval_sec: hb,
                max_concurrency: conc,
                duplicate_name_warning_enabled: chk_dup.is_active(),
                upload_max_file_size: cfg_clone.upload_max_file_size,
            upload_meta_retention_days: 7,
                transfer_retry_limit: cfg_clone.transfer_retry_limit,
            };
            let next = cfg_clone.updated(patch);
            match next.save() {
                Ok(()) => {
                    on_saved(next);
                    dlg.close();
                }
                Err(e) => fb.set_text(&format!("保存失败：{:#}", e)),
            }
            return;
        }
        dlg.close();
    });
    dialog.show();
}

/// P1 手动输入面板（端侧详设 §3.9 态 3：地址+端口输入 → 连接并校验）。
///
/// 返回 Some((host, port)) 表示用户提交了连接目标；None 表示取消。
pub fn build_manual_connect_panel<F>(cfg: &ClientConfig, on_submit: F) where
    F: Fn(String, u16) + 'static + 
    {
    let dialog = gtk4::Dialog::builder()
        .title("手动输入服务端地址")
        .modal(true)
        .build();
    let content = dialog.content_area();
    content.set_margin_top(12);
    content.set_margin_bottom(12);
    content.set_margin_start(12);
    content.set_margin_end(12);

    content.append(&gtk4::Label::new(Some("服务端地址（上次成功值已记忆）")));
    let row = gtk4::Box::new(Orientation::Horizontal, 6);
    let entry_host = gtk4::Entry::new();
    // 记忆上次成功值（本地配置——manual_host/manual_port）
    entry_host.set_text(&cfg.manual_host);
    entry_host.set_placeholder_text(Some("主机"));
    let entry_port = gtk4::Entry::new();
    entry_port.set_text(&cfg.manual_port.to_string());
    entry_port.set_placeholder_text(Some("端口"));
    row.append(&entry_host);
    row.append(&entry_port);
    content.append(&row);

    let feedback = gtk4::Label::new(Some(""));
    feedback.set_halign(gtk4::Align::Start);
    content.append(&feedback);

    // 注：回调式——GTK4 的 Dialog 无 visible() 可见性查询，禁阻塞轮询等待（会卡死事件循环）
    let fb = feedback.clone();
    dialog.connect_response(move |dlg, resp| {
        if resp == gtk4::ResponseType::Apply {
            let port = match entry_port.text().trim().parse::<u16>() {
                Ok(v) if v > 0 => v,
                _ => {
                    // 行内错误 + 停留本界面（不静默退出）
                    fb.set_text("端口必须是 1~65535 的整数");
                    return;
                }
            };
            let host = entry_host.text().trim().to_string();
            if host.is_empty() {
                fb.set_text("主机不能为空");
                return;
            }
            on_submit(host, port);
            dlg.close();
            return;
        }
        dlg.close();
    });
    dialog.show();
}


