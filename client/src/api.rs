
//! API 客户端（TASK-011/012：登录/保活/版本三端点客户端位）。
//!
//! 契约（20 §四 4.1/4.4/4.5）：统一信封 {code,message,data}；
//! 错误码 1001/1002/1003/1004/1005/2001/5001 由调用方按 state 状态机转导航。
//! reqwest blocking 客户端——gpui 同步渲染线程直接调用（M1+ 评估 tokio 异步化）。

use anyhow::{Context, Result};
pub use crate::upload_models::*;
use serde::{Deserialize, Serialize};
use std::time::Duration;

// TASK-062：统一信封与错误诊断已抽至 `api_envelope`（规则 22 拆分）；此处重导出，
// **既有调用点（`api::Envelope` / `api::ApiError`）零改动**。
pub use crate::api_envelope::{parse_envelope, ApiError, Envelope};


/// 登录成功 data（20 §4.1）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LoginData {
    pub token: String,
    pub expire_at: String,
    pub user: LoginUser,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LoginUser {
    pub id: i64,
    pub username: String,
    pub display_name: String,
    pub global_role: String,
    /// 项目角色列表（20 §4.1 增补；端侧详设 §3.9 账户菜单「角色（服务端下发）」）。
    ///
    /// <p>旧服务端不返回该字段时取空列表（serde default）——向后兼容。
    #[serde(default)]
    pub project_roles: Vec<ProjectRole>,
}

/// 项目角色（project_id + project_role；TASK-037）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProjectRole {
    pub project_id: i64,
    pub project_role: String,
}

/// ping 成功 data（20 §4.4：server_time/token_expire_at/heartbeat_interval）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PingData {
    pub server_time: String,
    pub token_expire_at: String,
    pub heartbeat_interval: u32,
}

/// version 成功 data（20 §4.5）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct VersionData {
    pub current_version: String,
    pub min_compatible_version: String,
    pub download_url: String,
    #[serde(default)]
    pub checksum: Option<String>,
}

/// 登录请求体（20 §4.1：username/password 必填）。
#[derive(Debug, Clone, Serialize)]
pub struct LoginRequest {
    pub username: String,
    pub password: String,
    pub client_info: String,
}



/// 端点路径常量（契约表客户端镜像，与 net/HttpRouter 注册表同源于 20 §四）。
pub mod paths {
    pub const LOGIN: &str = "/api/v1/auth/login";
    pub const LOGOUT: &str = "/api/v1/auth/logout";
    pub const PASSWORD: &str = "/api/v1/auth/password";
    pub const PING: &str = "/api/v1/ping";
    pub const VERSION: &str = "/api/v1/version";
    pub const HEALTH: &str = "/api/v1/health";
    /// TASK-025：M1 业务端点族客户端镜像（与 net/HttpRouter 注册表同源 20 §5.2/§5.3）。
    pub const PROJECTS: &str = "/api/v1/projects";
    pub const ASSETS: &str = "/api/v1/assets";
    /// 批量打包下载（20 §5.3；M3 F3.4）。
    pub const DOWNLOADS_BATCH: &str = "/api/v1/downloads/batch";
    /// uploads 族基址（分块 PUT / complete / 任务查询均以此外挂 taskId）。
    pub const UPLOADS: &str = "/api/v1/uploads";
    /// 上传预检端点（20 §5.3 / 01 §5.3 权威路径：POST /api/v1/uploads/prechecks）。
    /// 与族基址分开命名——预检是独立端点，误用 UPLOADS 会打到错误契约。
    pub const UPLOAD_PRECHECKS: &str = "/api/v1/uploads/prechecks";
    pub const CATEGORIES: &str = "/api/v1/categories";
    // 系统管理族常量在 admin_api::paths（P9 职责归位——本模块不再持有 admin 路径）。
}

/// HTTP 客户端（base_url 来自连接状态机产出；token 由会话态持有）。
///
/// 字段为 pub(crate)：P9 系统管理控制台的 API 方法落在独立模块 admin_api.rs
/// （跨文件 impl ApiClient），故需可见——但不对 crate 外暴露（保持封装边界）。
///
/// Clone：reqwest::blocking::Client 内部为 Arc，克隆共享连接池——P9 多标签页
/// 的刷新回调需要各自持有一份客户端句柄。
#[derive(Clone)]
pub struct ApiClient {
    pub(crate) base_url: String,
    /// HTTP 超时（毫秒）——flows 层复用本客户端时需要同一超时值。
    pub(crate) timeout_ms: u64,
    pub(crate) http: reqwest::blocking::Client,
}




impl ApiClient {
    pub fn new(base_url: String, timeout_ms: u64) -> Result<Self> {
        let http = reqwest::blocking::Client::builder()
            .timeout(Duration::from_millis(timeout_ms))
            .build()
            .context("HTTP 客户端构建失败")?;
        Ok(Self {
            base_url,
            timeout_ms,
            http,
        })
    }

    /// 登录（20 §4.1；失败返回 ApiError 携带错误码）。
    pub fn login(&self, username: &str, password: &str, client_info: &str) -> Result<LoginData> {
        let body = LoginRequest {
            username: username.to_string(),
            password: password.to_string(),
            client_info: client_info.to_string(),
        };
        let resp = self
            .http
            .post(format!("{}{}", self.base_url, paths::LOGIN))
            .json(&body)
            .send()
            .context("登录请求发送失败")?;
            let resp: Envelope<LoginData> = parse_envelope(resp, "登录响应")?;
        Self::unwrap_data(resp)
    }

    /// 保活（20 §4.4；Bearer Token；顺延 expire_at）。
    pub fn ping(&self, token: &str) -> Result<PingData> {
        let resp = self
            .http
            .get(format!("{}{}", self.base_url, paths::PING))
            .bearer_auth(token)
            .send()
            .context("保活请求发送失败")?;
            let resp: Envelope<PingData> = parse_envelope(resp, "保活响应")?;
        Self::unwrap_data(resp)
    }

    /// 版本检查（20 §4.5；免鉴权）。
    pub fn version(&self) -> Result<VersionData> {
        let resp = self
            .http
            .get(format!("{}{}", self.base_url, paths::VERSION))
            .send()
            .context("版本请求发送失败")?;
            let resp: Envelope<VersionData> = parse_envelope(resp, "版本响应")?;
        Self::unwrap_data(resp)
    }

    /// 信封解包：code=0 取 data；否则转 ApiError（错误码原样上传给状态机）。
    pub(crate) fn unwrap_data<T>(env: Envelope<T>) -> Result<T> {
        if env.code == "0" {
            env.data.ok_or_else(|| anyhow::anyhow!("响应缺 data（code=0）"))
        } else {
            Err(anyhow::anyhow!(ApiError {
                code: env.code,
                message: env.message,
            }))
        }
    }
}

// ---------------- TASK-025：M1 业务端点客户端位（项目/素材/版本/锁/审核） ----------------

/// 项目行（20 §5.2：id/name/status）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProjectRow {
    pub id: i64,
    pub name: String,
    #[serde(default)]
    pub status: String,
}

/// 项目列表 data（data.list/total）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProjectListData {
    #[serde(default)]
    pub list: Vec<ProjectRow>,
    #[serde(default)]
    pub total: i64,
}

/// 素材行（20 §5.3 列表：id/name/type/status/size/current_version_id）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AssetRow {
    pub id: i64,
    pub name: String,
    #[serde(default)]
    pub asset_type: Option<String>,
    #[serde(rename = "type", default)]
    pub type_raw: Option<String>,
    #[serde(default)]
    pub status: String,
    #[serde(default)]
    pub size: Option<i64>,
    #[serde(default)]
    pub current_version_id: Option<i64>,
}

/// 素材列表 data（data.list/total/page/size）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AssetListData {
    #[serde(default)]
    pub list: Vec<AssetRow>,
    #[serde(default)]
    pub total: i64,
    #[serde(default)]
    pub page: i64,
    #[serde(default)]
    pub size: i64,
}

/// 版本行（20 §5.3 versions：id/version_no/status/change_type/size）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct VersionRow {
    pub id: i64,
    pub version_no: i64,
    #[serde(default)]
    pub status: String,
    #[serde(default)]
    pub change_type: String,
    #[serde(default)]
    pub size: Option<i64>,
}

/// 版本历史 data（data.list/total/current_version_id）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct VersionListData {
    #[serde(default)]
    pub list: Vec<VersionRow>,
    #[serde(default)]
    pub total: i64,
    #[serde(default)]
    pub current_version_id: Option<i64>,
}

/// admin 族数据模型（P9 系统管理控制台使用方）。

/// 空业务载荷（lock/review 等无 data 或 data 为对象的端点通用兜底）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct EmptyData {}

impl ApiClient {
    fn get_env<T: serde::de::DeserializeOwned>(
        &self,
        path: &str,
        token: &str,
        project_id: i64,
    ) -> Result<T> {
        let resp = self
            .http
            .get(format!("{}{}", self.base_url, path))
            .bearer_auth(token)
            .header("X-Project-Id", project_id.to_string())
            .send()
            .context("GET 请求发送失败")?;
            let resp: Envelope<T> = parse_envelope(resp, "GET 响应")?;
        Self::unwrap_data(resp)
    }

    pub(crate) fn json_env<T: serde::de::DeserializeOwned, B: Serialize>(
        &self,
        method: reqwest::Method,
        path: &str,
        token: &str,
        project_id: i64,
        body: &B,
    ) -> Result<T> {
        let resp = self
            .http
            .request(method, format!("{}{}", self.base_url, path))
            .bearer_auth(token)
            .header("X-Project-Id", project_id.to_string())
            .json(body)
            .send()
            .context("业务请求发送失败")?;
            let resp: Envelope<T> = parse_envelope(resp, "业务响应")?;
        Self::unwrap_data(resp)
    }

    /// 业务请求（容忍空载荷成功响应——20 §二「无数据的成功响应 data 为 null」）。
    ///
    /// <p>与 json_env 的差别：data 为 null 且 code=0 视为**成功**（返回空载荷），
    /// 而非失败。契约明文允许空载荷成功（lock/unlock/review 等端点）——此前客户端
    /// 用严格解包把这些合法成功响应当成失败（live 实证：unlock 报「响应缺 data（code=0）」）。
    pub(crate) fn json_env_opt<T: serde::de::DeserializeOwned, B: Serialize>(
        &self,
        method: reqwest::Method,
        path: &str,
        token: &str,
        project_id: i64,
        body: &B,
    ) -> Result<()> {
        let resp = self
            .http
            .request(method, format!("{}{}", self.base_url, path))
            .bearer_auth(token)
            .header("X-Project-Id", project_id.to_string())
            .json(body)
            .send()
            .context("业务请求发送失败")?;
            let resp: Envelope<T> = parse_envelope(resp, "业务响应")?;
        if resp.code == "0" {
            // data 为 null 或有值均视为成功（空载荷端点契约允许 null）
            return Ok(());
        }
        Err(anyhow::anyhow!(ApiError {
            code: resp.code,
            message: resp.message,
        }))
    }

    /// 项目列表（20 §5.2 projects；分页 size=100 覆盖 MVP 规模）。
    pub fn list_projects(&self, token: &str) -> Result<ProjectListData> {
        let resp = self
            .http
            .get(format!(
                "{}{}?page=1&size={}",
                self.base_url, paths::PROJECTS, 100
            ))
            .bearer_auth(token)
            .send()
            .context("项目列表请求失败")?;
            let resp: Envelope<ProjectListData> = parse_envelope(resp, "项目列表")?;
        Self::unwrap_data(resp)
    }

    /// 素材列表（20 §5.3 assets；分页 + 状态筛）。
    pub fn list_assets(
        &self,
        token: &str,
        project_id: i64,
        page: i64,
        size: i64,
        status: Option<&str>,
    ) -> Result<AssetListData> {
        let mut path = format!(
            "{}?page={}&size={}",
            paths::ASSETS,
            page,
            size
        );
        if let Some(st) = status {
            path.push_str(&format!("&status={}", st));
        }
        self.get_env(&path, token, project_id)
    }

    /// 版本历史（20 §5.3 versions；分页）。
    pub fn list_versions(
        &self,
        token: &str,
        project_id: i64,
        asset_id: i64,
    ) -> Result<VersionListData> {
        self.get_env(
            &format!("{}/{}/versions", paths::ASSETS, asset_id),
            token,
            project_id,
        )
    }

    /// 加锁（20 §5.3 lock；持锁人本人重复加锁=续期）。
    pub fn lock_asset(&self, token: &str, project_id: i64, asset_id: i64) -> Result<()> {
        let body = serde_json::json!({});
        self.json_env_opt::<EmptyData, _>(
            reqwest::Method::PUT,
            &format!("{}/{}/lock", paths::ASSETS, asset_id),
            token,
            project_id,
            &body,
        )
    }

    /// 解锁（本人或系统管理员强制）。
    pub fn unlock_asset(&self, token: &str, project_id: i64, asset_id: i64) -> Result<()> {
        let body = serde_json::json!({});
        self.json_env_opt::<EmptyData, _>(
            reqwest::Method::DELETE,
            &format!("{}/{}/lock", paths::ASSETS, asset_id),
            token,
            project_id,
            &body,
        )
    }

    /// 审核提交（20 §5.3 review；result=APPROVED/REJECTED，退回必须带意见）。
    pub fn submit_review(
        &self,
        token: &str,
        project_id: i64,
        asset_id: i64,
        version_no: i64,
        result: &str,
        comment: Option<&str>,
        // TASK-030：评审批注（图上标注 JSON 数组文本；None 不传）
        annotations: Option<&str>,
    ) -> Result<()> {
        let body = serde_json::json!({
            "version_no": version_no,
            "result": result,
            "comment": comment,
            "annotations": annotations,
        });
        self.json_env_opt::<EmptyData, _>(
            reqwest::Method::POST,
            &format!("{}/{}/review", paths::ASSETS, asset_id),
            token,
            project_id,
            &body,
        )
    }
}

// ---------------- TASK-025 续轮：上传链路客户端位（init/chunk/complete；20 §5.3 上传端点族） ----------------

impl ApiClient {
    /// 上传预检/初始化（秒传命中即返回 instant 语义——complete 才落素材）。
    pub fn upload_init(
        &self,
        token: &str,
        project_id: i64,
        category_id: i64,
        name: &str,
        sha256: &str,
        size: i64,
    ) -> Result<UploadInitData> {
        let body = serde_json::json!({
            "category_id": category_id,
            "name": name,
            "sha256": sha256,
            "size": size,
        });
        let resp = self
            .http
            .post(format!("{}{}", self.base_url, paths::UPLOAD_PRECHECKS))
            .bearer_auth(token)
            .header("X-Project-Id", project_id.to_string())
            .json(&body)
            .send()
            .context("上传预检请求失败")?;
            let resp: Envelope<UploadInitData> = parse_envelope(resp, "上传预检")?;
        Self::unwrap_data(resp)
    }

    /// 分块上传（PUT /uploads/{taskId}/chunks/{index}；body=原始字节）。
    pub fn upload_chunk(
        &self,
        token: &str,
        project_id: i64,
        task_id: i64,
        index: i64,
        bytes: Vec<u8>,
    ) -> Result<()> {
        let resp = self
            .http
            .put(format!(
                "{}{}/{}/chunks/{}",
                self.base_url, paths::UPLOADS, task_id, index
            ))
            .bearer_auth(token)
            .header("X-Project-Id", project_id.to_string())
            .body(bytes)
            .send()
            .context("分块上传失败")?;
            let resp: Envelope<EmptyData> = parse_envelope(resp, "分块响应")?;
        Self::unwrap_data(resp)
        .map(|_| ())
    }

    /// 上传完成（服务端合并校验 sha256 → 落素材与版本）。
    pub fn upload_complete(
        &self,
        token: &str,
        project_id: i64,
        task_id: i64,
    ) -> Result<UploadCompleteData> {
        let resp = self
            .http
            .post(format!("{}{}/{}/complete", self.base_url, paths::UPLOADS, task_id))
            .bearer_auth(token)
            .header("X-Project-Id", project_id.to_string())
            .send()
            .context("上传完成请求失败")?;
            let resp: Envelope<UploadCompleteData> = parse_envelope(resp, "上传完成")?;
        Self::unwrap_data(resp)
    }
}

// ---------------- TASK-025 收尾：目录树客户端位（上传向导选目录用） ----------------

/// 目录节点（20 §5.2 categories 树：id/parent_id/name/children 递归）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CategoryNode {
    pub id: i64,
    #[serde(default)]
    pub parent_id: Option<i64>,
    pub name: String,
    #[serde(default)]
    pub children: Vec<CategoryNode>,
}

impl ApiClient {
    /// 目录树（20 §5.2 GET /categories；树形返回，客户端拍平成「深度+名称」行）。
    pub fn list_categories(
        &self,
        token: &str,
        project_id: i64,
    ) -> Result<Vec<(i64, String)>> {
        let resp = self
            .http
            .get(format!("{}{}", self.base_url, paths::CATEGORIES))
            .bearer_auth(token)
            .header("X-Project-Id", project_id.to_string())
            .send()
            .context("目录树请求失败")?;
            let resp: Envelope<Vec<CategoryNode>> = parse_envelope(resp, "目录树")?;
        let roots = Self::unwrap_data(resp)?;
        let mut out = Vec::new();
        fn walk(nodes: &[CategoryNode], depth: usize, out: &mut Vec<(i64, String)>) {
            for n in nodes {
                out.push((n.id, format!("{}{}", "　".repeat(depth), n.name)));
                walk(&n.children, depth + 1, out);
            }
        }
        walk(&roots, 0, &mut out);
        Ok(out)
    }
}

impl ApiClient {
/// 创建目录（20 §5.2 POST /categories；上传向导首跑自建目录用）。
    pub fn create_category(
        &self,
        token: &str,
        project_id: i64,
        name: &str,
    ) -> Result<i64> {
        let body = serde_json::json!({ "name": name });
        #[derive(serde::Deserialize)]
        struct CatData {
            id: i64,
        }
        let resp = self
            .http
            .post(format!("{}{}", self.base_url, paths::CATEGORIES))
            .bearer_auth(token)
            .header("X-Project-Id", project_id.to_string())
            .json(&body)
            .send()
            .context("创建目录请求失败")?;
            let resp: Envelope<CatData> = parse_envelope(resp, "创建目录")?;
        let data = Self::unwrap_data(resp)?;
        Ok(data.id)
    }

    /// 上传任务态查询（断点续传：位图回显 + 已收块数）。
    pub fn get_task(&self, token: &str, project_id: i64, task_id: i64) -> Result<UploadTaskData> {
        let resp = self
            .http
            .get(format!("{}{}/{}", self.base_url, paths::UPLOADS, task_id))
            .bearer_auth(token)
            .header("X-Project-Id", project_id.to_string())
            .send()
            .context("上传任务查询失败")?;
            let resp: Envelope<UploadTaskData> = parse_envelope(resp, "上传任务")?;
        Self::unwrap_data(resp)
    }

}
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn paths_mirror_server_contract_table() {
        assert_eq!(paths::LOGIN, "/api/v1/auth/login");
        assert_eq!(paths::LOGOUT, "/api/v1/auth/logout");
        assert_eq!(paths::PASSWORD, "/api/v1/auth/password");
        assert_eq!(paths::PING, "/api/v1/ping");
        assert_eq!(paths::VERSION, "/api/v1/version");
        assert_eq!(paths::HEALTH, "/api/v1/health");
        assert_eq!(paths::PROJECTS, "/api/v1/projects");
        assert_eq!(paths::ASSETS, "/api/v1/assets");
        assert_eq!(paths::UPLOADS, "/api/v1/uploads");
        assert_eq!(paths::UPLOAD_PRECHECKS, "/api/v1/uploads/prechecks");
        assert_eq!(paths::CATEGORIES, "/api/v1/categories");
        // admin 族路径已迁至 admin_api::paths（P9 职责归位）
        assert_eq!(crate::admin_api::paths::ADMIN_STATS, "/api/v1/admin/stats");
        assert_eq!(crate::admin_api::paths::ADMIN_EXPORTS, "/api/v1/admin/exports");
        assert_eq!(crate::admin_api::paths::ADMIN_AUDIT_LOGS, "/api/v1/admin/audit-logs");
    }

    #[test]
    fn envelope_serde_roundtrip_login() {
        // 与 20 §4.1 成功响应同构的信封 JSON
        let json = "{\"code\":\"0\",\"message\":\"ok\",\"data\":{\"token\":\"abc\",\"expire_at\":\"2026-12-06T12:00:00\",\"user\":{\"id\":1,\"username\":\"u\",\"display_name\":\"U\",\"global_role\":\"USER\"}}}";
        let env: Envelope<LoginData> = serde_json::from_str(json).unwrap();
        assert_eq!(env.code, "0");
        let data = env.data.unwrap();
        assert_eq!(data.token, "abc");
        assert_eq!(data.user.global_role, "USER");
    }

    #[test]
    fn envelope_error_code_passthrough() {
        // 1001 失败信封（20 §三错误码）
        let json = "{\"code\":\"1001\",\"message\":\"wrong\",\"data\":null}";
        let env: Envelope<LoginData> = serde_json::from_str(json).unwrap();
        assert_eq!(env.code, "1001");
        assert!(env.data.is_none());
    }

    #[test]
    fn client_construction_ok() {
        let c = ApiClient::new("http://127.0.0.1:18760".to_string(), 5000);
        assert!(c.is_ok());
    }

    #[test]
    fn ping_version_serde_roundtrip() {
        let pj = "{\"server_time\":\"t\",\"token_expire_at\":\"e\",\"heartbeat_interval\":30}";
        let p: PingData = serde_json::from_str(pj).unwrap();
        assert_eq!(p.heartbeat_interval, 30);
        let vj = "{\"current_version\":\"1\",\"min_compatible_version\":\"1\",\"download_url\":\"u\"}";
        let v: VersionData = serde_json::from_str(vj).unwrap();
        assert!(v.checksum.is_none(), "checksum 可选：缺失即 None");
    }

}

// ---- 认证域端点（20 §四 4.2 登出 / 4.3 改密 / 4.6 健康检查）----

impl ApiClient {
    /// 登出（20 §4.2；Token 作废，服务端写 LOGOUT 审计）。
    pub fn logout(&self, token: &str) -> Result<()> {
        let resp = self
            .http
            .post(format!("{}{}", self.base_url, paths::LOGOUT))
            .bearer_auth(token)
            .send()
            .context("登出请求失败")?;
            let resp: Envelope<serde_json::Value> = parse_envelope(resp, "登出响应")?;
        ApiClient::unwrap_data(resp).map(|_| ())
    }

    /// 改密（20 §4.3；旧口令校验通过后更新，并失效该用户其他会话）。
    pub fn change_password(
        &self,
        token: &str,
        old_password: &str,
        new_password: &str,
    ) -> Result<()> {
        let body = serde_json::json!({
            "old_password": old_password,
            "new_password": new_password,
        });
        let resp = self
            .http
            .post(format!("{}{}", self.base_url, paths::PASSWORD))
            .bearer_auth(token)
            .json(&body)
            .send()
            .context("改密请求失败")?;
            let resp: Envelope<serde_json::Value> = parse_envelope(resp, "改密响应")?;
        ApiClient::unwrap_data(resp).map(|_| ())
    }

    /// 健康检查（20 §4.6；聚合 MySQL/RustFS 探活，不阻断登录）。
    pub fn health(&self) -> Result<serde_json::Value> {
        let resp = self
            .http
            .get(format!("{}{}", self.base_url, paths::HEALTH))
            .send()
            .context("健康检查请求失败")?;
            let resp: Envelope<serde_json::Value> = parse_envelope(resp, "健康检查响应")?;
        ApiClient::unwrap_data(resp)
    }

}
