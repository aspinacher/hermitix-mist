//! 客户端下载操作行（单文件当前版本 + 批量当前页 zip）。
//!
//! 由 `ui.rs` 按主题拆出（规则 22：控制单体文件体量——ui.rs 一度达 856 行超限）。

use crate::state::SessionState;
use crate::SharedApp;
use gtk4::prelude::*;
use gtk4::Orientation;

/// 构建下载操作行（端侧详设 §3.7 / §3.5：单文件直下 + 批量 zip 服务端流式打包）。
pub fn build_download_row(app_state: &SharedApp, status: &gtk4::Label) -> gtk4::Box {
    // 下载当前选中素材（TASK-041：M3 F3.4 binary 当前版本内容流；队列登记下载方向）
    let download_row = gtk4::Box::new(Orientation::Horizontal, 6);
    {
        let btn_dl = gtk4::Button::with_label("下载当前版本");
        let st_dl = app_state.clone();
        let status_dl = status.clone();
        btn_dl.connect_clicked(move |_| {
            let (base, token, pid, asset, current_version) = {
                let s = st_dl.borrow();
                let token = match &s.session {
                    SessionState::LoggedIn { token, .. } => token.clone(),
                    _ => String::new(),
                };
                let asset = s.biz.selected_asset.clone();
                // 当前版本号取版本面板中的最大 version_no（版本链只增不减）
                let current_version = s
                    .biz
                    .versions
                    .iter()
                    .map(|v| v.version_no)
                    .max()
                    .unwrap_or(0);
                (
                    s.base_addr.clone().unwrap_or_default(),
                    token,
                    s.biz.current_project,
                    asset,
                    current_version,
                )
            };
            if token.is_empty() {
                status_dl.set_text("下载前需先登录");
                return;
            }
            let Some(asset) = asset else {
                status_dl.set_text("请先在素材列表选中一个素材");
                return;
            };
            // 登记可重试的下载项（失败后可重试/转手动——端侧详设 §3.5 状态集「失败-重试 n/3」）
            let queue_index = crate::transfer_queue::push_download_item_with_action(
                &asset.name,
                Some(crate::transfer_queue::RetryAction::DownloadBinary {
                    base: base.clone(),
                    token: token.clone(),
                    project_id: pid,
                    asset_id: asset.id,
                    name: asset.name.clone(),
                    version_no: current_version,
                }),
            );
            // 工作线程只做网络（reqwest blocking）；结果经 channel 回主线程更新队列/状态
            // （Rc<RefCell<MistApp>> 非 Send，不可跨线程——同上传流程范式）。
            let (tx_msg, rx_msg) = std::sync::mpsc::channel::<(bool, String)>();
            let rx_shared = std::sync::Arc::new(std::sync::Mutex::new(rx_msg));
            {
                let rx_msg = rx_shared.clone();
                let status3 = status_dl.clone();
                let st3 = st_dl.clone();
                gtk4::glib::timeout_add_local(std::time::Duration::from_millis(50), move || {
                    let msg = { rx_msg.lock().unwrap().try_recv() };
                    match msg {
                        Ok((ok, detail)) => {
                            crate::transfer_queue::finish_upload_item(queue_index, ok, Some(detail.clone()));
                            let mut s = st3.borrow_mut();
                            s.status_line = if ok {
                                format!("下载完成：{}", detail)
                            } else {
                                format!("下载失败：{}", detail)
                            };
                            status3.set_text(&s.status_line);
                            return gtk4::glib::ControlFlow::Break;
                        }
                        Err(_) => return gtk4::glib::ControlFlow::Continue,
                    }
                });
            }
            let asset_id = asset.id;
            let asset_name = asset.name.clone();
            std::thread::spawn(move || {
                let client = crate::api::ApiClient::new(base, 15000);
                let result = match client {
                    Ok(c) => c
                        .download_asset_binary(&token, pid, asset_id)
                        .map_err(|e| e.to_string()),
                    Err(e) => Err(format!("{:#}", e)),
                };
                let _ = tx_msg.send(match result {
                    Ok(bytes) => match dirs::download_dir() {
                        Some(d) => {
                            let path = d.join(format!("hermitix-{}-v{}.bin", asset_name, current_version));
                            match std::fs::write(&path, &bytes) {
                                Ok(()) => (true, format!("{} 字节 → {}", bytes.len(), path.display())),
                                Err(e) => (false, format!("落盘失败：{}", e)),
                            }
                        }
                        None => (false, "无法解析下载目录".to_string()),
                    },
                    Err(e) => (false, e),
                });
            });
        });
        download_row.append(&btn_dl);

        // 批量 zip 下载（端侧详设 §3.7：批量 zip 服务端流式打包——客户端只收流 + 队列进度）
        let btn_batch = gtk4::Button::with_label("批量下载当前页（zip）");
        let st_batch = app_state.clone();
        let status_batch = status.clone();
        btn_batch.connect_clicked(move |_| {
            let (base, token, pid, ids) = {
                let s = st_batch.borrow();
                let token = match &s.session {
                    SessionState::LoggedIn { token, .. } => token.clone(),
                    _ => String::new(),
                };
                let ids: Vec<i64> = s.biz.assets.iter().map(|a| a.id).collect();
                (
                    s.base_addr.clone().unwrap_or_default(),
                    token,
                    s.biz.current_project,
                    ids,
                )
            };
            if token.is_empty() {
                status_batch.set_text("下载前需先登录");
                return;
            }
            if ids.is_empty() {
                status_batch.set_text("当前页无素材可下载");
                return;
            }
            let count = ids.len();
            let queue_index = crate::transfer_queue::push_download_item_with_action(
                &format!("批量 zip（{} 个素材）", count),
                Some(crate::transfer_queue::RetryAction::DownloadBatch {
                    base: base.clone(),
                    token: token.clone(),
                    project_id: pid,
                    asset_ids: ids.clone(),
                }),
            );
            // 工作线程收流 + 回写队列进度；结果经 channel 回主线程
            let (tx_msg, rx_msg) = std::sync::mpsc::channel::<(bool, String)>();
            let rx_shared = std::sync::Arc::new(std::sync::Mutex::new(rx_msg));
            {
                let rx_msg = rx_shared.clone();
                let status3 = status_batch.clone();
                let st3 = st_batch.clone();
                gtk4::glib::timeout_add_local(std::time::Duration::from_millis(50), move || {
                    let msg = { rx_msg.lock().unwrap().try_recv() };
                    match msg {
                        Ok((ok, detail)) => {
                            crate::transfer_queue::finish_upload_item(
                                queue_index, ok, Some(detail.clone()),
                            );
                            let mut s = st3.borrow_mut();
                            s.status_line = if ok {
                                format!("批量下载完成：{}", detail)
                            } else {
                                format!("批量下载失败：{}", detail)
                            };
                            status3.set_text(&s.status_line);
                            return gtk4::glib::ControlFlow::Break;
                        }
                        Err(_) => return gtk4::glib::ControlFlow::Continue,
                    }
                });
            }
            std::thread::spawn(move || {
                let result = match crate::api::ApiClient::new(base, 30000) {
                    Ok(c) => c
                        .download_batch_zip_with_progress(&token, pid, &ids, |recv, total| {
                            crate::transfer_queue::update_download_progress(
                                queue_index, recv, total,
                            );
                        })
                        .map_err(|e| e.to_string()),
                    Err(e) => Err(format!("{:#}", e)),
                };
                let _ = tx_msg.send(match result {
                    Ok(bytes) => match dirs::download_dir() {
                        Some(d) => {
                            let path = d.join(format!("hermitix-batch-{}.zip", pid));
                            match std::fs::write(&path, &bytes) {
                                Ok(()) => (true, format!("{} 字节 → {}", bytes.len(), path.display())),
                                Err(e) => (false, format!("落盘失败：{}", e)),
                            }
                        }
                        None => (false, "无法解析下载目录".to_string()),
                    },
                    Err(e) => (false, e),
                });
            });
        });
        download_row.append(&btn_batch);
    }
    download_row
}
