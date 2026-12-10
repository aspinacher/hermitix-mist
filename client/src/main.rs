//! hermitix-mist 客户端（GTK4 原生 GUI，TASK-011/012；2026-12-08 用户指示由 gpui 回归 GTK4——CR）。
//! 技术栈（01 §6.2 CR 2026-12-08）：Rust + GTK4 + reqwest + mdns-sd。
//! M1 边界：单窗口（GtkStack 页切换：登录页 ↔ 业务主页）+ 状态机接线 + 项目/素材/版本/锁/审核操作位；
//! 双窗口问题随本次重构消除（历史：gpui 版 main() 同时开登录窗与占位主窗且未设不透明底）。

mod admin;
mod admin_api;
mod admin_dialogs;
mod api;
mod api_envelope;
mod cli;
mod config;
mod discovery;
mod download_api;
mod download_ui;
mod flows;
mod recycle;
mod recycle_api;
mod settings;
mod state;
mod transfer_queue;
mod transfer_queue_model;
mod transfer_queue_view;
mod ui;
mod upload_precheck;
mod upload_resume;
mod upload_ui;
mod upload_models;
#[cfg(test)]
mod upload_models_test;

use config::ClientConfig;
use gtk4::prelude::*;
use gtk4::{Application, ApplicationWindow, Stack};
use state::{ConnSource, ConnState, SessionState};
use std::cell::RefCell;
use std::rc::Rc;

/// 客户端构建版本常量（version 提示位的本地比较基准；发布流水线随版本号更新）。
pub const CLIENT_VERSION: &str = "0.1.0";

/// 全局应用状态（连接态 + 会话态 + 版本提示位 + 配置快照 + 选中服务端地址）。
struct MistApp {
    #[allow(dead_code)] // 设置界面（M1）读取；连接目标解析已用
    config: ClientConfig,
    conn: ConnState,
    session: SessionState,
    version_hint: state::VersionHint,
    /// 当前选中的服务端基址（http://host:port）——连接状态机产出
    base_addr: Option<String>,
    login_username: String,
    login_password: String,
    status_line: String,
    /// TASK-025：M1 业务态（项目选择器/素材列表/版本面板）
    biz: state::BusinessState,
    /// 服务端健康摘要（20 §4.6 聚合探活结果；空串=未检查）
    health_text: String,
}

impl MistApp {
    fn new(config: ClientConfig) -> Self {
        Self {
            conn: ConnState::Idle,
            session: SessionState::LoggedOut,
            version_hint: state::VersionHint::default(),
            config,
            base_addr: None,
            login_username: String::new(),
            login_password: String::new(),
            biz: state::BusinessState::default(),
            health_text: String::new(),
            status_line: "就绪".to_string(),
        }
    }

    /// 连接目标解析（状态机首位→次位，20/14 §三：mDNS>手动>默认）。
    ///
    /// 优先序由 ConnState::first_attempt 给出（状态机唯一真源）；
    /// 仅当首选为 Discovery 时才做 mDNS IO 探测（探测失败落到 Manual）。
    fn resolve_connection(&mut self) {
        self.status_line = "正在解析服务端地址…".to_string();
        let Some((source, addr)) = ConnState::first_attempt(&self.config) else {
            self.conn = ConnState::FailedStayManual {
                addr: String::new(),
                reason: "无可用连接目标（discovery 关闭且手动/默认地址为空）".to_string(),
            };
            self.status_line = "无可用连接目标：请在设置页填写服务端地址".to_string();
            return;
        };
        let (source, addr) = if source == ConnSource::Discovery {
            // mDNS 实际探测（探测失败自动落到 Manual）
            flows::resolve_target(&self.config)
        } else {
            (source, addr)
        };
        self.conn = ConnState::Connecting {
            source,
            addr: addr.clone(),
        };
        self.base_addr = Some(format!("http://{}", addr));
        self.status_line = format!("目标已解析：{}", addr);
    }

    /// 降级到下一级目标（状态机降级链：Discovery→Manual→Default→停留手输）。
    fn fallback_default(&mut self) {
        match self.conn.fallback(&self.config) {
            Some((source, addr)) => {
                self.conn = ConnState::Connecting {
                    source,
                    addr: addr.clone(),
                };
                self.base_addr = Some(format!("http://{}", addr));
                self.status_line = format!("已降级到下一目标：{}", addr);
            }
            None => {
                // 降级链尽头——停留手输（14 §三：三者均失败时显式报错并停留在手动输入界面）
                self.conn = ConnState::FailedStayManual {
                    addr: self
                        .base_addr
                        .clone()
                        .unwrap_or_default()
                        .trim_start_matches("http://")
                        .to_string(),
                    reason: "三级目标均不可用：请手动填写服务端地址后重试".to_string(),
                };
                self.status_line = "三级目标均不可用：请手动填写服务端地址后重试".to_string();
            }
        }
    }

    /// 登录（TASK-012：按钮→flows→会话态迁移）。
    fn do_login(&mut self) {
        let Some(base) = self.base_addr.clone() else {
            self.status_line = "请先解析服务端地址".to_string();
            return;
        };
        let u = self.login_username.clone();
        let p = self.login_password.clone();
        self.status_line = "登录中…".to_string();
        match flows::login(&base, self.config.timeout_ms, &u, &p) {
            Ok(data) => {
                // 项目角色（20 §4.1 data.user.project_roles）——P10 入口判定用
                let project_roles: Vec<(i64, String)> = data
                    .user
                    .project_roles
                    .iter()
                    .map(|pr| (pr.project_id, pr.project_role.clone()))
                    .collect();
                // 过期态重登走 on_relogin（Expired→LoggedIn）；其余态走 on_login
                self.session = if matches!(self.session, SessionState::Expired) {
                    self.session.on_relogin(
                        data.token,
                        data.expire_at,
                        data.user.global_role.clone(),
                        project_roles,
                    )
                } else {
                    SessionState::on_login(
                        &self.session,
                        data.token,
                        data.expire_at,
                        data.user.global_role.clone(),
                        project_roles,
                    )
                };
                self.conn = ConnState::Connected {
                    source: ConnSource::Manual,
                    addr: base.trim_start_matches("http://").to_string(),
                };
                self.status_line = format!("登录成功：{}", data.user.username);
                self.login_password.clear();
                // 健康探活（20 §4.6；失败不阻断登录——组件状态另行展示）
                self.refresh_health();
            }
            Err(e) => {
                // 1004/1005 不由登录产生；其余错误码原样回显（防枚举不细化）
                self.session = SessionState::LoggedOut;
                self.status_line = format!("登录失败：{}", e);
            }
        }
    }

    /// 业务请求失败统一处理：Token 被拒（1004/1005）→ 会话置 Expired（引导重登）。
    ///
    /// <p>此前 SessionState::on_token_rejected 与 SessionState::Expired 已实现却无调用点
    /// ——会话过期态不可达（14 §三 三态机缺「过期」一态的落地）。本方法补上该调用点。
    ///
    /// <p>错误入参为 flows 层归一后的 ApiError（业务错误保 code/message，传输错误 code="transport"）。
    fn handle_api_error(&mut self, e: &crate::api::ApiError) {
        if crate::state::SessionState::is_session_invalid_code(&e.code) {
            self.session = self.session.on_token_rejected();
            self.status_line = format!("会话已失效（{}），请重新登录", e.message);
            return;
        }
        self.status_line = e.message.clone();
    }

    /// 版本检查（提示位：提示不阻断，20 §4.5）。
    fn do_version_check(&mut self) {
        let Some(base) = self.base_addr.clone() else {
            self.status_line = "请先解析服务端地址".to_string();
            return;
        };
        match flows::version_check(&base, self.config.timeout_ms) {
            Ok(hint) => {
                self.version_hint = hint;
                self.status_line = "版本检查完成".to_string();
            }
            Err(e) => {
                self.status_line = format!("版本检查失败（不阻断）：{}", e);
            }
        }
    }
    // ---------------- TASK-025：M1 业务操作（flows 调用 + biz 状态更新） ----------------

    /// 手动连接（端侧详设 §3.9 态 3）：用户显式给出地址+端口 → 直接进入 Connecting(Manual)。
    ///
    /// <p>手输目标优先于 mDNS/默认（用户已明确指定）；失败时调用方负责行内错误与停留。
    fn connect_manual(&mut self, host: &str, port: u16) {
        self.conn = crate::state::ConnState::retry_manual(host, port);
        let addr = format!("{}:{}", host, port);
        self.base_addr = Some(format!("http://{}", addr));
        self.status_line = format!("手动目标：{}", addr);
    }

    /// 健康探活（20 §4.6）：聚合 MySQL/RustFS 状态；失败不阻断流程（显式记录原因）。
    fn refresh_health(&mut self) {
        let Some(base) = self.base_addr.clone() else {
            return;
        };
        match crate::api::ApiClient::new(base, self.config.timeout_ms) {
            Ok(c) => match c.health() {
                Ok(v) => {
                    let status = v
                        .get("status")
                        .and_then(|s| s.as_str())
                        .unwrap_or("unknown");
                    self.health_text = format!("{}", status);
                }
                Err(e) => self.health_text = format!("检查失败：{}", e),
            },
            Err(e) => self.health_text = format!("客户端构建失败：{:#}", e),
        }
    }

    /// 登出（20 §4.2）：服务端 Token 作废 + 写 LOGOUT 审计；本地置 LoggedOut。
    ///
    /// 注：服务端失败不阻断本地登出（本地 token 必须丢弃——否则会话残留）。
    fn do_logout(&mut self) {
        let token = match &self.session {
            SessionState::LoggedIn { token, .. } => Some(token.clone()),
            _ => None,
        };
        let base = self.base_addr.clone();
        if let (Some(base), Some(token)) = (base, token) {
            match flows::logout(&base, self.config.timeout_ms, &token) {
                Ok(()) => self.status_line = "已登出".to_string(),
                Err(e) => self.status_line = format!("登出请求失败（本地会话已清除）：{}", e),
            }
        } else {
            self.status_line = "已登出".to_string();
        }
        self.session = self.session.on_logout();
        self.biz = crate::state::BusinessState::default();
    }

    fn base_addr_or_bail(&mut self) -> Option<String> {
        match &self.base_addr {
            Some(b) => Some(b.clone()),
            None => {
                self.status_line = "未连接：请先解析服务端地址".into();
                None
            }
        }
    }

    fn require_token(&mut self) -> Option<String> {
        match &self.session {
            SessionState::LoggedIn { token, .. } => Some(token.clone()),
            _ => {
                self.status_line = "未登录：请先登录".into();
                None
            }
        }
    }

    fn refresh_projects(&mut self) {
        let (Some(base), Some(token)) = (self.base_addr_or_bail(), self.require_token()) else {
            return;
        };
        match flows::list_projects_flow(&base, 8000, &token) {
            Ok(items) => {
                self.status_line = format!("项目加载完成：{} 个", items.len());
                self.biz.projects = items;
            }
            Err(e) => self.handle_api_error(&e),
        }
    }

    fn select_project(&mut self, id: i64) {
        self.biz.current_project = id;
        self.biz.selected_asset = None;
        self.biz.versions.clear();
        self.refresh_assets();
    }

    fn refresh_assets(&mut self) {
        let (Some(base), Some(token)) = (self.base_addr_or_bail(), self.require_token()) else {
            return;
        };
        let pid = self.biz.current_project;
        let page = self.biz.asset_page.max(1);
        match flows::list_assets_flow(&base, 8000, &token, pid, page, None) {
            Ok((items, total)) => {
                self.status_line = format!("素材加载完成：本页 {} / 共 {}", items.len(), total);
                self.biz.assets = items;
                self.biz.asset_total = total;
            }
            Err(e) => self.handle_api_error(&e),
        }
    }

    fn select_asset(&mut self, id: i64) {
        let Some(item) = self.biz.assets.iter().find(|a| a.id == id).cloned() else {
            return;
        };
        self.biz.selected_asset = Some(item.clone());
        let (Some(base), Some(token)) = (self.base_addr_or_bail(), self.require_token()) else {
            return;
        };
        let pid = self.biz.current_project;
        match flows::list_versions_flow(&base, 8000, &token, pid, id) {
            Ok((versions, current)) => {
                self.biz.versions = versions;
                self.status_line = format!("版本面板：素材 {} 当前版本 {:?}，共 {} 版", id, current, self.biz.versions.len());
            }
            Err(e) => self.handle_api_error(&e),
        }
    }

    fn lock_selected(&mut self) {
        let (Some(base), Some(token)) = (self.base_addr_or_bail(), self.require_token()) else {
            return;
        };
        let Some(asset) = self.biz.selected_asset.clone() else {
            self.status_line = "未选中素材".into();
            return;
        };
        let pid = self.biz.current_project;
        match flows::lock_flow(&base, 8000, &token, pid, asset.id) {
            Ok(()) => {
                self.biz.selected_locked = true;
                self.status_line = format!("素材 {} 已加锁（续期语义）", asset.name);
            }
            Err(e) => self.handle_api_error(&e),
        }
    }

    fn unlock_selected(&mut self) {
        let (Some(base), Some(token)) = (self.base_addr_or_bail(), self.require_token()) else {
            return;
        };
        let Some(asset) = self.biz.selected_asset.clone() else {
            self.status_line = "未选中素材".into();
            return;
        };
        let pid = self.biz.current_project;
        match flows::unlock_flow(&base, 8000, &token, pid, asset.id) {
            Ok(()) => {
                self.biz.selected_locked = false;
                self.status_line = format!("素材 {} 已解锁", asset.name);
            }
            Err(e) => self.handle_api_error(&e),
        }
    }

    fn review_selected(&mut self, approve: bool) {
        self.review_with_annotations(approve, None)
    }

    /// TASK-030：带批注的审核提交（annotations 为图上标注 JSON 数组文本；None 不传）。
    fn review_with_annotations(&mut self, approve: bool, annotations: Option<&str>) {
        let (Some(base), Some(token)) = (self.base_addr_or_bail(), self.require_token()) else {
            return;
        };
        let Some(asset) = self.biz.selected_asset.clone() else {
            self.status_line = "未选中素材".into();
            return;
        };
        let Some(latest) = self.biz.versions.iter().max_by_key(|v| v.version_no).cloned() else {
            self.status_line = "该素材无版本可审".into();
            return;
        };
        let pid = self.biz.current_project;
        let result = if approve { "APPROVED" } else { "REJECTED" };
        let comment = if approve { None } else { Some("客户端退回：请整改后重新提交") };
        match flows::review_flow(&base, 8000, &token, pid, asset.id, latest.version_no, result, comment, annotations) {
            Ok(()) => {
                self.status_line = format!("素材 {} v{} 审核 {}", asset.name, latest.version_no, result);
                self.select_asset(asset.id);
            }
            Err(e) => self.handle_api_error(&e),
        }
    }

}

/// 登录窗（TASK-011/012：输入 + 登录按钮 + 地址解析/降级按钮）。

// ---------------- GTK4 单窗 UI（TASK-025 CR 重构：登录页 ↔ 业务主页 Stack 切换） ----------------

/// 共享应用状态（GTK 单线程；blocking HTTP 在局域网时延可接受，异步化随传输队列演进）。
type SharedApp = Rc<RefCell<MistApp>>;

fn main() {
    // TASK-013：CLI 冒烟模式（无头等效通道，与 GUI 共用 flows 层；先于 GTK 初始化）
    let argv: Vec<String> = std::env::args().collect();
    if let Some(smoke) = cli::parse_smoke_args(&argv) {
        let config = ClientConfig::load_or_create().unwrap_or_else(|e| {
            eprintln!("config load failed: {}", e);
            ClientConfig::default()
        });
        std::process::exit(cli::run_smoke(&config, &smoke));
    }
    let config = ClientConfig::load_or_create().unwrap_or_else(|e| {
        eprintln!("配置加载失败，使用缺省值：{}", e);
        ClientConfig::default()
    });

    // GTK4 单窗应用：一个 ApplicationWindow，GtkStack 页切换（登录页 ↔ 业务主页）
    let app = Application::builder()
        .application_id("com.hermitix.mist")
        .build();
    app.connect_activate(move |app| {
        let mist = MistApp::new(config.clone());
        let app_state: SharedApp = Rc::new(RefCell::new(mist));
        // 启动即解析连接目标（TASK-012：自动优先；失败停留手输由界面按钮兜底）
        app_state.borrow_mut().resolve_connection();

        let window = ApplicationWindow::builder()
            .application(app)
            .title("hermitix-mist 素材管理")
            .default_width(1080)
            .default_height(680)
            .build();

        let stack = Stack::new();
        window.set_child(Some(&stack));

        // 先建业务主页（登录成功切页用），再建登录页
        let (
            main_page,
            _status_main,
            _projects_row,
            _assets_col,
            _versions_col,
            _detail,
            admin_entry_slot,
        ) = ui::build_main_page(&app_state, &window);
        let login_page = ui::build_login_page(&app_state, &stack, &main_page);
        stack.add_named(&main_page, Some("main"));
        stack.add_named(&login_page, Some("login"));
        stack.set_visible_child(&login_page);

        // P9 系统管理控制台（TASK-035；16 §3.9 视图 H 六标签页）
        // H4 越权入口不渲染：仅系统管理员登录后才构造本页并挂入口按钮——
        // 非管理员连页面对象都不存在（不是「构造后隐藏」）。
        // 挂载时机：登录成功回调（见 build_login_page 的登录按钮回调）。
        // P9 挂载上下文（登录成功后填充 token/项目/角色，再挂页面）
        let admin_stack = stack.clone();
        let admin_ctx = admin::AdminContext {
            token: String::new(),
            base_addr: String::new(),
            project_id: 0,
            timeout_ms: app_state.borrow().config.timeout_ms,
            is_sys_admin: false,
        };
        admin::register_mount_context(admin_stack, admin_ctx, admin_entry_slot.clone());

        // P10 回收站（TASK-037；16 §3.10 + 原型视图 I）
        // H4 越权入口不渲染：仅项目管理员/系统管理员登录后才构造本页并挂入口按钮。
        let recycle_stack = stack.clone();
        let recycle_ctx = recycle::RecycleContext {
            token: String::new(),
            base_addr: String::new(),
            project_id: None,
            timeout_ms: app_state.borrow().config.timeout_ms,
            is_sys_admin: false,
            can_see: false,
        };
        recycle::register_mount_context(recycle_stack, recycle_ctx, admin_entry_slot.clone());

        // P6 传输队列（TASK-040；16 §3.5 视图 F 底部面板）——顶栏「传输队列」入口
        let queue_stack = stack.clone();
        let queue_panel = crate::transfer_queue::build_transfer_queue_panel();
        let queue_root = queue_panel.root.clone();
        queue_stack.add_named(&queue_root, Some("queue"));
        let btn_queue = gtk4::Button::with_label("传输队列");
        {
            let q_stack = queue_stack.clone();
            btn_queue.connect_clicked(move |_| {
                q_stack.set_visible_child_name("queue");
            });
        }
        admin_entry_slot.append(&btn_queue);

        // 队列刷新回调：登录后与手动刷新共用（需会话 token 与当前项目）
        let queue_state = app_state.clone();
        let queue_panel_for_btn = queue_panel.clone();
        queue_panel.refresh_btn.connect_clicked(move |_| {
            let (base, token, pid, timeout_ms) = {
                let s = queue_state.borrow();
                let token = match &s.session {
                    crate::state::SessionState::LoggedIn { token, .. } => token.clone(),
                    _ => String::new(),
                };
                (
                    s.base_addr.clone().unwrap_or_default(),
                    token,
                    s.biz.current_project,
                    s.config.timeout_ms,
                )
            };
            if token.is_empty() {
                queue_panel_for_btn.status.set_text("队列刷新需先登录");
                return;
            }
            match crate::api::ApiClient::new(base, timeout_ms) {
                Ok(c) => crate::transfer_queue::refresh_queue(&c, &token, pid, &queue_panel_for_btn),
                Err(e) => queue_panel_for_btn
                    .status
                    .set_text(&format!("客户端构建失败：{:#}", e)),
            }
        });

        // 登录成功 → 主页首屏（连接/会话/版本标签填充）
    // TASK-050：重启恢复已移入 upload_ui::build_upload_section（恢复项需渲染「继续」按钮 → 必须在队列列建成之后）
        window.present();
    });
    app.run();
}
