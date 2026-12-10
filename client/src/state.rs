//! 连接状态机（TASK-012：自动 mDNS > 手动 > 默认，失败停留手输界面）。
//!
//! 契约（01 §6.3 / 14 §三）：三级优先 + 失败停留 + Token 会话三态。
//! 纯逻辑无 IO——IO 由 discovery/api 模块承担，本模块单测全覆盖。

use crate::config::ClientConfig;

/// 连接来源（状态机三级优先序）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ConnSource {
    /// 首位：mDNS 自动发现（_hermitix._tcp.local.）
    Discovery,
    /// 次位：手输界面地址
    Manual,
    /// 末位：配置默认地址
    Default,
}

impl ConnSource {
    pub fn label(&self) -> &'static str {
        match self {
            ConnSource::Discovery => "自动发现",
            ConnSource::Manual => "手动输入",
            ConnSource::Default => "默认地址",
        }
    }
}

/// 连接状态机（M0：未连接→连接中→已连接/停留在手输）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ConnState {
    /// 启动初态（尚未尝试）
    Idle,
    /// 正在尝试连接（携带来源与目标地址）
    Connecting { source: ConnSource, addr: String },
    /// 已连接（source 记录实际生效来源，供界面回显）
    #[allow(dead_code)] // TASK-012 UI 接线后构造
    Connected { source: ConnSource, addr: String },
    /// 失败并停留手输界面（14 §三：失败停留手输，用户可改地址重试或切默认）
    #[allow(dead_code)] // TASK-012 UI 接线后构造
    FailedStayManual { addr: String, reason: String },
}

/// Token 会话三态（TASK-012：登录/续期/过期引导重登）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SessionState {
    /// 未登录
    LoggedOut,
    /// 已登录（token 密文不落日志；expire_at 为 RFC3339 字符串；
    /// global_role 为全局角色——H4「越权入口不渲染」的判定依据，登录时从
    /// 20 §4.1 响应 data.user.global_role 取，不得丢弃）
    LoggedIn {
        token: String,
        expire_at: String,
        global_role: String,
        /// 项目角色列表（TASK-037；20 §4.1 data.user.project_roles）。
        ///
        /// <p>端侧详设 §3.9 P10：回收站入口「项目管理员/系统管理员渲染」——
        /// 项目级判定依据（系统管理员走全局视图，见 is_sys_admin）。
        project_roles: Vec<(i64, String)>,
    },
    /// 已过期（引导重登：界面出现登录引导位）
    Expired,
}

/// 版本检查提示（20 §4.5：提示不阻断——TASK-012 提示位）。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct VersionHint {
    pub current: Option<String>,
    pub min_compatible: Option<String>,
    pub download_url: Option<String>,
    /// 是否存在可升级提示（current != 本地版本时由调用方置位）
    pub update_available: bool,
}

impl ConnState {
    /// 状态机推进：从 Idle 按优先序产出首个待尝试目标。
    /// 返回 None 表示三级均不可用（discovery 关闭且手动/默认均空——配置缺省引导场景）。
    pub fn first_attempt(cfg: &ClientConfig) -> Option<(ConnSource, String)> {
        if cfg.discovery_enabled {
            return Some((ConnSource::Discovery, "mDNS:_hermitix._tcp.local.".to_string()));
        }
        Some((ConnSource::Manual, format!("{}:{}", cfg.manual_host, cfg.manual_port)))
    }

    /// 尝试失败后的降级推进（Discovery→Manual→Default→停留手输）。
    /// 返回 None 表示已无下一级（停留在手输界面）。
    pub fn fallback(&self, cfg: &ClientConfig) -> Option<(ConnSource, String)> {
        match self {
            ConnState::Connecting {
                source: ConnSource::Discovery,
                ..
            }
            | ConnState::Idle => Some((
                ConnSource::Manual,
                format!("{}:{}", cfg.manual_host, cfg.manual_port),
            )),
            ConnState::Connecting {
                source: ConnSource::Manual,
                ..
            } => Some((
                ConnSource::Default,
                format!("{}:{}", cfg.default_host, cfg.default_port),
            )),
            ConnState::Connecting {
                source: ConnSource::Default,
                ..
            }
            | ConnState::FailedStayManual { .. } => None,
            ConnState::Connected { .. } => None,
        }
    }

    /// 用户在手输界面改地址重试（Manual 优先级重置换）。
    pub fn retry_manual(host: &str, port: u16) -> Self {
        ConnState::Connecting {
            source: ConnSource::Manual,
            addr: format!("{}:{}", host, port),
        }
    }
}

impl SessionState {
    /// 登录成功→LoggedIn（token/expire_at/global_role/project_roles 来自 20 §4.1 登录响应 data）。
    pub fn on_login(
        &self,
        token: String,
        expire_at: String,
        global_role: String,
        project_roles: Vec<(i64, String)>,
    ) -> Self {
        SessionState::LoggedIn {
            token,
            expire_at,
            global_role,
            project_roles,
        }
    }

    /// 是否系统管理员（H4：P9 系统管理入口仅系统管理员渲染——越权入口不渲染）。
    pub fn is_sys_admin(&self) -> bool {
        matches!(self, SessionState::LoggedIn { global_role, .. } if global_role == "SYS_ADMIN")
    }

    /// 是否项目管理员（H4：P10 回收站入口「项目管理员/系统管理员渲染」）。
    ///
    /// <p>端侧详设 §3.9 P10 行：项目级回收站视图对项目管理员开放，全局视图对系统管理员开放。
    pub fn is_project_admin(&self, project_id: i64) -> bool {
        matches!(self, SessionState::LoggedIn { project_roles, .. }
            if project_roles.iter().any(|(pid, role)| *pid == project_id && role == "PROJECT_ADMIN"))
    }

    /// 是否可见 P10 回收站入口（系统管理员全局视图 / 任一项目的项目管理员）。
    pub fn can_see_recycle(&self, current_project_id: Option<i64>) -> bool {
        if self.is_sys_admin() {
            return true;
        }
        match current_project_id {
            Some(pid) => self.is_project_admin(pid),
            None => false,
        }
    }

    /// 业务错误码是否意味着会话失效（1004 Token 无效/过期、1005 未认证）。
    ///
    /// <p>判定口径集中在此（纯逻辑、可测）：UI 层据此决定是否切到 Expired 引导重登。
    pub fn is_session_invalid_code(code: &str) -> bool {
        code == "1004" || code == "1005"
    }

    /// 收到 1004/1005（Token 无效/过期）→Expired（引导重登）。
    pub fn on_token_rejected(&self) -> Self {
        if matches!(self, SessionState::LoggedIn { .. }) {
            SessionState::Expired
        } else {
            self.clone()
        }
    }

    /// 重登成功（Expired→LoggedIn）。
    pub fn on_relogin(
        &self,
        token: String,
        expire_at: String,
        global_role: String,
        project_roles: Vec<(i64, String)>,
    ) -> Self {
        SessionState::LoggedIn {
            token,
            expire_at,
            global_role,
            project_roles,
        }
    }

    /// 登出→LoggedOut。
    pub fn on_logout(&self) -> Self {
        let _ = self;
        SessionState::LoggedOut
    }

    pub fn is_logged_in(&self) -> bool {
        matches!(self, SessionState::LoggedIn { .. })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cfg(discovery: bool, manual: (&str, u16), default: (&str, u16)) -> ClientConfig {
        ClientConfig::default().updated(crate::config::ConfigPatch {
            manual_host: manual.0.to_string(),
            manual_port: manual.1,
            default_host: default.0.to_string(),
            default_port: default.1,
            discovery_enabled: discovery,
            timeout_ms: 10_000,
            cache_limit_mb: 512,
            heartbeat_interval_sec: 30,
            max_concurrency: 3,
            duplicate_name_warning_enabled: true,
            upload_max_file_size: 5_368_709_120,
            upload_meta_retention_days: 7,
            transfer_retry_limit: 3,
        })
    }

    #[test]
    fn first_attempt_prefers_discovery() {
        let c = cfg(true, ("10.0.0.9", 8000), ("127.0.0.1", 8760));
        let (src, addr) = ConnState::first_attempt(&c).unwrap();
        assert_eq!(src, ConnSource::Discovery);
        assert!(addr.contains("_hermitix._tcp"));
    }

    #[test]
    fn first_attempt_skips_discovery_when_disabled() {
        let c = cfg(false, ("10.0.0.9", 8000), ("127.0.0.1", 8760));
        let (src, addr) = ConnState::first_attempt(&c).unwrap();
        assert_eq!(src, ConnSource::Manual);
        assert_eq!(addr, "10.0.0.9:8000");
    }

    #[test]
    fn fallback_chain_discovery_manual_default_then_stay() {
        let c = cfg(true, ("10.0.0.9", 8000), ("127.0.0.1", 8760));
        // Discovery 失败 → Manual
        let mut st = ConnState::Idle;
        let (src, _addr) = st.fallback(&c).unwrap();
        assert_eq!(src, ConnSource::Manual);
        st = ConnState::Connecting {
            source: ConnSource::Discovery,
            addr: "mDNS".into(),
        };
        let (src2, addr2) = st.fallback(&c).unwrap();
        assert_eq!(src2, ConnSource::Manual);
        assert_eq!(addr2, "10.0.0.9:8000");
        // Manual 失败 → Default
        st = ConnState::Connecting {
            source: ConnSource::Manual,
            addr: addr2,
        };
        let (src3, addr3) = st.fallback(&c).unwrap();
        assert_eq!(src3, ConnSource::Default);
        assert_eq!(addr3, "127.0.0.1:8760");
        // Default 失败 → 无下一级（停留手输）
        st = ConnState::Connecting {
            source: ConnSource::Default,
            addr: addr3,
        };
        assert!(st.fallback(&c).is_none());
    }

    #[test]
    fn manual_retry_resets_to_manual_priority() {
        let st = ConnState::retry_manual("192.168.1.10", 9000);
        match st {
            ConnState::Connecting { source, addr } => {
                assert_eq!(source, ConnSource::Manual);
                assert_eq!(addr, "192.168.1.10:9000");
            }
            other => panic!("unexpected: {:?}", other),
        }
    }

    #[test]
    fn session_invalid_codes_detected() {
        // 正例：Token 被拒的两码
        assert!(SessionState::is_session_invalid_code("1004"));
        assert!(SessionState::is_session_invalid_code("1005"));
        // 反例：其他错误码不置 Expired（否则一次普通业务失败就把用户踢出登录）
        assert!(!SessionState::is_session_invalid_code("1006"));
        assert!(!SessionState::is_session_invalid_code("3002"));
        assert!(!SessionState::is_session_invalid_code("transport"));
    }

    #[test]
    fn token_rejected_moves_logged_in_to_expired() {
        // 正例：已登录遇 Token 被拒 → Expired（引导重登）
        let logged_in = SessionState::LoggedIn {
            token: "t".into(),
            expire_at: "2026-12-09T00:00:00".into(),
            global_role: "USER".into(),
            project_roles: Vec::new(),
        };
        assert_eq!(logged_in.on_token_rejected(), SessionState::Expired);
        // 反例：未登录态遇 Token 被拒不应变成 Expired（语义不同：从未登录）
        assert_eq!(SessionState::LoggedOut.on_token_rejected(), SessionState::LoggedOut);
    }

    #[test]
    fn session_transitions() {
        let s = SessionState::LoggedOut;
        assert!(!s.is_logged_in());
        let s = s.on_login(
            "tok".into(),
            "2026-12-06T12:00:00Z".into(),
            "USER".into(),
            Vec::new(),
        );
        assert!(s.is_logged_in());
        let s = s.on_token_rejected();
        assert_eq!(s, SessionState::Expired);
        // 未登录态收到拒绝不变（防御重复导航）
        assert_eq!(SessionState::LoggedOut.on_token_rejected(), SessionState::LoggedOut);
        let s = s.on_relogin(
            "tok2".into(),
            "2026-12-06T13:00:00Z".into(),
            "USER".into(),
            Vec::new(),
        );
        assert!(s.is_logged_in());
        assert_eq!(s.on_logout(), SessionState::LoggedOut);
    }
}

// ---------------- TASK-025：M1 业务态（项目选择器/素材列表/版本面板） ----------------

/// 素材列表行快照（与 api::AssetRow 解耦：UI 只需要展示字段）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AssetItem {
    pub id: i64,
    pub name: String,
    pub status: String,
    pub size: i64,
}

/// 版本行快照（版本面板）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VersionItem {
    pub version_no: i64,
    pub status: String,
    pub change_type: String,
}

/// 项目行快照（项目切换器）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProjectItem {
    pub id: i64,
    pub name: String,
}

/// M1 业务态（附着在 MistApp；由 flows 拉取后更新，控件不各自持状态）。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct BusinessState {
    /// 项目切换器：可选项目（id+name）
    pub projects: Vec<ProjectItem>,
    /// 当前选中项目（未选=0）
    pub current_project: i64,
    /// 素材列表（当前项目，当前页）
    pub assets: Vec<AssetItem>,
    pub asset_total: i64,
    pub asset_page: i64,
    /// 选中的素材（版本面板数据源；未选=None）
    pub selected_asset: Option<AssetItem>,
    /// 版本面板：选中素材的版本历史
    pub versions: Vec<VersionItem>,
    /// 锁定态（选中素材是否被锁——操作位渲染输入）
    pub selected_locked: bool,
}

#[cfg(test)]
mod admin_gate_tests {
    use super::*;

    /// 造一个带指定角色的已登录会话。
    fn logged_in(role: &str) -> SessionState {
        SessionState::LoggedIn {
            token: "t".into(),
            expire_at: "2026-12-09T00:00:00".into(),
            global_role: role.into(),
            project_roles: Vec::new(),
        }
    }

    #[test]
    fn sys_admin_gate_allows_only_sys_admin() {
        // 正例：系统管理员可见 P9 入口（H4）
        assert!(logged_in("SYS_ADMIN").is_sys_admin());
        // 反例：其他角色不得见——越权入口不渲染
        assert!(!logged_in("USER").is_sys_admin());
        assert!(!logged_in("PROJECT_ADMIN").is_sys_admin());
        assert!(!logged_in("").is_sys_admin());
        // 反例：未登录/过期态一律不可见
        assert!(!SessionState::LoggedOut.is_sys_admin());
        assert!(!SessionState::Expired.is_sys_admin());
    }

    #[test]
    fn login_keeps_global_role() {
        // 登录响应里的全局角色必须被保留——H4 判定依赖它（此前被丢弃）
        let s = SessionState::LoggedOut.on_login(
            "tok".into(),
            "exp".into(),
            "SYS_ADMIN".into(),
            Vec::new(),
        );
        assert!(s.is_sys_admin());
        let m = matches!(
            s,
            SessionState::LoggedIn { global_role, .. } if global_role == "SYS_ADMIN"
        );
        assert!(m, "角色随会话态保留");
    }

    /// 造一个带项目角色的已登录会话。
    fn with_roles(global_role: &str, roles: &[(i64, &str)]) -> SessionState {
        SessionState::LoggedIn {
            token: "t".into(),
            expire_at: "2026-12-09T00:00:00".into(),
            global_role: global_role.into(),
            project_roles: roles
                .iter()
                .map(|(pid, role)| (*pid, role.to_string()))
                .collect(),
        }
    }

    #[test]
    fn recycle_gate_allows_project_admin_and_sys_admin() {
        // 正例：系统管理员可见 P10 入口（全局视图）
        assert!(with_roles("SYS_ADMIN", &[]).can_see_recycle(Some(7)));
        assert!(with_roles("SYS_ADMIN", &[]).can_see_recycle(None));
        // 正例：本项目的项目管理员可见（项目级视图）
        assert!(with_roles("USER", &[(7, "PROJECT_ADMIN")]).can_see_recycle(Some(7)));
        // 反例：项目管理员在别的项目不可见（角色按项目判定）
        assert!(!with_roles("USER", &[(7, "PROJECT_ADMIN")]).can_see_recycle(Some(8)));
        // 反例：普通成员不可见（越权入口不渲染）
        assert!(!with_roles("USER", &[(7, "PROJECT_MEMBER")]).can_see_recycle(Some(7)));
        assert!(!with_roles("USER", &[]).can_see_recycle(Some(7)));
        // 反例：未登录/过期态一律不可见
        assert!(!SessionState::LoggedOut.can_see_recycle(Some(7)));
        assert!(!SessionState::Expired.can_see_recycle(Some(7)));
    }
}