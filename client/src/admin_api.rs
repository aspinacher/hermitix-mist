//! P9 系统管理控制台·数据模型（16 §3.9 视图 H 六标签页；20 §5.1 admin/games 端点族）。
//!
//! 与 api.rs 的端点常量/请求方法配套：本模块只放**响应数据结构**，
//! 避免 api.rs 继续膨胀（规则 22 代码文件 800 行上限）。

use serde::{Deserialize, Serialize};

/// 账户行（P9 账户管理标签页；20 §5.1 GET /api/v1/admin/users）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct AdminUserRow {
    #[serde(default)]
    pub id: i64,
    #[serde(default)]
    pub username: String,
    #[serde(default)]
    pub display_name: Option<String>,
    /// 全局角色（SYS_ADMIN / USER 等；20 §4.1 字典值域）。
    #[serde(default)]
    pub global_role: String,
    /// 账户状态（ACTIVE / DISABLED）。
    #[serde(default)]
    pub status: String,
    #[serde(default)]
    pub created_at: Option<String>,
}

/// 账户列表（分页：list/total/page/size）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct AdminUserListData {
    #[serde(default)]
    pub list: Vec<AdminUserRow>,
    #[serde(default)]
    pub total: i64,
    #[serde(default)]
    pub page: i64,
    #[serde(default)]
    pub size: i64,
}

/// 创建账户请求（20 §5.1 POST /api/v1/admin/users）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct CreateUserRequest {
    pub username: String,
    pub password: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub display_name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub global_role: Option<String>,
}

/// 编辑账户请求（20 §5.1 PUT /api/v1/admin/users/{userId}）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct UpdateUserRequest {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub display_name: Option<String>,
    /// 状态切换（DISABLED 禁用 / ACTIVE 启用；无物理删除——M1 §3）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub status: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub new_password: Option<String>,
}

/// 系统配置行（P9 系统配置标签页；20 §5.1 GET /api/v1/admin/configs）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct AdminConfigRow {
    #[serde(default)]
    pub key: String,
    #[serde(default)]
    pub value: String,
    #[serde(default)]
    pub description: Option<String>,
    #[serde(default)]
    pub updated_by: Option<i64>,
    #[serde(default)]
    pub updated_at: Option<String>,
}

/// 配置列表。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct AdminConfigListData {
    #[serde(default)]
    pub list: Vec<AdminConfigRow>,
    #[serde(default)]
    pub total: i64,
    #[serde(default)]
    pub page: i64,
    #[serde(default)]
    pub size: i64,
}

/// 更新配置请求（写审计 CFG_UPDATE）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct UpdateConfigRequest {
    pub value: String,
}

/// 游戏行（P9 游戏接入标签页；20 §5.1 GET /api/v1/games）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct GameRow {
    #[serde(default)]
    pub id: i64,
    #[serde(default)]
    pub game_code: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub project_id: Option<i64>,
    /// 游戏状态（ACTIVE / DISABLED——停用即阻断全部密钥链路，A7 判定）。
    #[serde(default)]
    pub status: String,
    #[serde(default)]
    pub remark: Option<String>,
    #[serde(default)]
    pub created_at: Option<String>,
    /// 已签发密钥数（原型视图 H 游戏接入表「密钥」列）。
    #[serde(default)]
    pub api_key_count: i64,
}

/// 游戏列表。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct GameListData {
    #[serde(default)]
    pub list: Vec<GameRow>,
    #[serde(default)]
    pub total: i64,
}

/// 创建游戏请求（1:1 绑定项目；uk 碰撞即拒签）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct CreateGameRequest {
    pub game_code: String,
    pub name: String,
    pub project_id: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub remark: Option<String>,
}

/// 密钥行（P9 游戏接入标签页；20 §5.1 GET /api/v1/games/{gameId}/api-keys）。
///
/// 明文不回显——只可见 8 位前缀（原型视图 H 游戏接入表；密钥 SHA-256 散列落库）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ApiKeyRow {
    #[serde(default)]
    pub key_id: i64,
    #[serde(default)]
    pub key_prefix: String,
    #[serde(default)]
    pub status: String,
    #[serde(default)]
    pub expire_at: Option<String>,
    #[serde(default)]
    pub last_used_at: Option<String>,
    #[serde(default)]
    pub created_at: Option<String>,
    #[serde(default)]
    pub revoked_at: Option<String>,
}

/// 密钥列表。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ApiKeyListData {
    #[serde(default)]
    pub list: Vec<ApiKeyRow>,
    #[serde(default)]
    pub total: i64,
}

/// 签发密钥请求。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct IssueApiKeyRequest {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub remark: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub expire_at: Option<String>,
}

/// 签发密钥响应（明文仅此一次——之后只见前缀）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct IssueApiKeyResponse {
    #[serde(default)]
    pub key_id: i64,
    #[serde(default)]
    pub game_id: i64,
    #[serde(default)]
    pub key_prefix: String,
    /// 明文密钥（仅本次响应返回；不落库不进日志）。
    #[serde(default)]
    pub api_key: Option<String>,
    #[serde(default)]
    pub status: String,
    #[serde(default)]
    pub expire_at: Option<String>,
    #[serde(default)]
    pub notice: Option<String>,
}

/// 轮换密钥响应（新明文一次返回；旧密钥即时吊销）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct RotateApiKeyResponse {
    #[serde(default)]
    pub key_id: i64,
    #[serde(default)]
    pub game_id: i64,
    #[serde(default)]
    pub key_prefix: String,
    /// 新明文（仅本次响应返回）。
    #[serde(default)]
    pub api_key: Option<String>,
    #[serde(default)]
    pub status: String,
    #[serde(default)]
    pub expire_at: Option<String>,
    #[serde(default)]
    pub notice: Option<String>,
}

// ---------------------------------------------------------------------------
// P9 系统管理控制台的 API 方法（16 §3.9 视图 H 六标签页；20 §5.1 admin/games 端点族）
//
// 与 api.rs 的既有方法同属 ApiClient——此处以独立文件的 impl 块承载，
// 避免 api.rs 继续膨胀（规则 22 代码文件 800 行上限）。
// ---------------------------------------------------------------------------

use anyhow::{Context, Result};
use serde::de::DeserializeOwned;

use crate::api::{ApiClient, Envelope};

/// P9 端点路径常量（契约表客户端镜像；与 api.rs::paths 同源于 20 §5.1/§5.5）。
pub mod paths {
    /// 账户列表/创建（20 §5.1）。
    pub const ADMIN_USERS: &str = "/api/v1/admin/users";
    /// 系统配置列表（20 §5.1）。
    pub const ADMIN_CONFIGS: &str = "/api/v1/admin/configs";
    /// 存储统计（20 §5.1）。
    pub const ADMIN_STATS: &str = "/api/v1/admin/stats";
    /// 资产导出（20 §5.1）。
    pub const ADMIN_EXPORTS: &str = "/api/v1/admin/exports";
    /// 审计检索（20 §5.1）。
    pub const ADMIN_AUDIT_LOGS: &str = "/api/v1/admin/audit-logs";
    /// 游戏列表/创建（20 §5.5）。
    pub const GAMES: &str = "/api/v1/games";
    // 注：回收站路径常量在 recycle_api::paths（P10 职责归位——本模块不再持有 recycle 路径）。
}

/// 通用 GET（无项目头——admin 族为全局视图）。
fn get_global<T: DeserializeOwned>(c: &ApiClient, path: &str, token: &str) -> Result<T> {
    let resp: Envelope<T> = c
        .http
        .get(format!("{}{}", c.base_url, path))
        .bearer_auth(token)
        .send()
        .context("GET 请求发送失败")?
        .json()
        .context("GET 响应解析失败")?;
    ApiClient::unwrap_data(resp)
}

/// 通用请求（带/不带项目头）。
fn request<T: DeserializeOwned, B: serde::Serialize>(
    c: &ApiClient,
    method: reqwest::Method,
    path: &str,
    token: &str,
    project_id: Option<i64>,
    body: Option<&B>,
) -> Result<T> {
    let mut req = c
        .http
        .request(method, format!("{}{}", c.base_url, path))
        .bearer_auth(token);
    if let Some(pid) = project_id {
        req = req.header("X-Project-Id", pid.to_string());
    }
    if let Some(b) = body {
        req = req.json(b);
    }
    let resp: Envelope<T> = req
        .send()
        .context("业务请求发送失败")?
        .json()
        .context("业务响应解析失败")?;
    ApiClient::unwrap_data(resp)
}

impl ApiClient {
    /// 账户列表（P9 账户管理；20 §5.1 GET /api/v1/admin/users；分页 + 状态筛）。
    pub fn list_admin_users(
        &self,
        token: &str,
        status: Option<&str>,
        page: i64,
        size: i64,
    ) -> Result<AdminUserListData> {
        let mut path = format!(
            "{}{}?page={}&size={}",
            self.base_url, paths::ADMIN_USERS, page, size
        );
        if let Some(s) = status {
            path.push_str(&format!("&status={}", s));
        }
        let resp: Envelope<AdminUserListData> = self
            .http
            .get(path)
            .bearer_auth(token)
            .send()
            .context("账户列表请求失败")?
            .json()
            .context("账户列表解析失败")?;
        ApiClient::unwrap_data(resp)
    }

    /// 创建账户（P9 账户管理；20 §5.1 POST /api/v1/admin/users）。
    pub fn create_admin_user(&self, token: &str, req: &CreateUserRequest) -> Result<AdminUserRow> {
        request(
            self,
            reqwest::Method::POST,
            paths::ADMIN_USERS,
            token,
            None,
            Some(req),
        )
    }

    /// 编辑账户（禁用/启用/重置口令；20 §5.1 PUT /api/v1/admin/users/{userId}）。
    pub fn update_admin_user(
        &self,
        token: &str,
        user_id: i64,
        req: &UpdateUserRequest,
    ) -> Result<AdminUserRow> {
        request(
            self,
            reqwest::Method::PUT,
            &format!("{}/{}", paths::ADMIN_USERS, user_id),
            token,
            None,
            Some(req),
        )
    }

    /// 配置列表（P9 系统配置；20 §5.1 GET /api/v1/admin/configs）。
    pub fn list_admin_configs(
        &self,
        token: &str,
        page: i64,
        size: i64,
    ) -> Result<AdminConfigListData> {
        let path = format!(
            "{}{}?page={}&size={}",
            self.base_url, paths::ADMIN_CONFIGS, page, size
        );
        let resp: Envelope<AdminConfigListData> = self
            .http
            .get(path)
            .bearer_auth(token)
            .send()
            .context("配置列表请求失败")?
            .json()
            .context("配置列表解析失败")?;
        ApiClient::unwrap_data(resp)
    }

    /// 更新配置（写审计 CFG_UPDATE；20 §5.1 PUT /api/v1/admin/configs/{key}）。
    pub fn update_admin_config(
        &self,
        token: &str,
        key: &str,
        req: &UpdateConfigRequest,
    ) -> Result<AdminConfigRow> {
        request(
            self,
            reqwest::Method::PUT,
            &format!("{}/{}", paths::ADMIN_CONFIGS, key),
            token,
            None,
            Some(req),
        )
    }

    /// 游戏列表（P9 游戏接入；20 §5.1 GET /api/v1/games）。
    pub fn list_games(&self, token: &str) -> Result<GameListData> {
        get_global(self, paths::GAMES, token)
    }

    /// 创建游戏（1:1 绑定项目；uk 碰撞即拒签；20 §5.1 POST /api/v1/games）。
    pub fn create_game(&self, token: &str, req: &CreateGameRequest) -> Result<GameRow> {
        request(
            self,
            reqwest::Method::POST,
            paths::GAMES,
            token,
            None,
            Some(req),
        )
    }

    /// 密钥列表（P9 游戏接入；20 §5.1 GET /api/v1/games/{gameId}/api-keys；明文不回显）。
    pub fn list_game_keys(&self, token: &str, game_id: i64) -> Result<ApiKeyListData> {
        get_global(self, &format!("{}/{}/api-keys", paths::GAMES, game_id), token)
    }

    /// 签发密钥（明文仅此响应返回一次；20 §5.1 POST /api/v1/games/{gameId}/api-keys）。
    pub fn issue_game_key(
        &self,
        token: &str,
        game_id: i64,
        req: &IssueApiKeyRequest,
    ) -> Result<IssueApiKeyResponse> {
        request(
            self,
            reqwest::Method::POST,
            &format!("{}/{}/api-keys", paths::GAMES, game_id),
            token,
            None,
            Some(req),
        )
    }

    /// 轮换密钥（旧密钥即时吊销 + 新签；20 §5.1 POST /api/v1/api-keys/{keyId}/rotate）。
    pub fn rotate_game_key(&self, token: &str, key_id: i64) -> Result<RotateApiKeyResponse> {
        request(
            self,
            reqwest::Method::POST,
            &format!("/api/v1/api-keys/{}/rotate", key_id),
            token,
            None,
            None::<&serde_json::Value>,
        )
    }

    /// 吊销密钥（即时生效；20 §5.1 DELETE /api/v1/api-keys/{keyId}）。
    pub fn revoke_game_key(&self, token: &str, key_id: i64) -> Result<serde_json::Value> {
        request(
            self,
            reqwest::Method::DELETE,
            &format!("/api/v1/api-keys/{}", key_id),
            token,
            None,
            None::<&serde_json::Value>,
        )
    }
}
// ---- admin 族数据模型（P9 使用方；由 api.rs 重导出） ----

/// 存储统计（M6 F6.3；20 §5.1 GET /api/v1/admin/stats）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct StorageStatsData {
    #[serde(default)]
    pub project_id: Option<i64>,
    #[serde(default)]
    pub capacity: StorageCapacity,
    #[serde(default)]
    pub top_projects: Vec<StorageTopProject>,
    #[serde(default)]
    pub type_distribution: Vec<StorageTypeRow>,
}

/// 容量总览（去重节省量=逻辑总量−物理占用，M6 S3 口径）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct StorageCapacity {
    #[serde(default)]
    pub logical_total_bytes: i64,
    #[serde(default)]
    pub physical_bytes: i64,
    #[serde(default)]
    pub dedup_saved_bytes: i64,
    #[serde(default)]
    pub asset_count: i64,
    #[serde(default)]
    pub version_count: i64,
}

/// 项目占用 Top 行。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct StorageTopProject {
    #[serde(default)]
    pub project_id: Option<i64>,
    #[serde(default)]
    pub project_name: Option<String>,
    #[serde(default)]
    pub logical_bytes: i64,
    #[serde(default)]
    pub asset_count: i64,
}

/// 类型分布行（12 大类）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct StorageTypeRow {
    #[serde(default)]
    pub r#type: String,
    #[serde(default)]
    pub asset_count: i64,
    #[serde(default)]
    pub current_bytes: i64,
}

/// 审计检索结果（M6 F6.2；20 §5.1 GET /api/v1/admin/audit-logs）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct AuditLogListData {
    #[serde(default)]
    pub list: Vec<AuditLogRow>,
    #[serde(default)]
    pub total: i64,
    #[serde(default)]
    pub page: i64,
    #[serde(default)]
    pub size: i64,
}

/// 审计行（audit_log；20 §5.1 列表字段）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct AuditLogRow {
    #[serde(default)]
    pub id: i64,
    #[serde(default)]
    pub user_id: i64,
    #[serde(default)]
    pub action: String,
    #[serde(default)]
    pub target_type: Option<String>,
    #[serde(default)]
    pub target_id: Option<i64>,
    #[serde(default)]
    pub project_id: Option<i64>,
    #[serde(default)]
    pub detail_json: Option<String>,
    #[serde(default)]
    pub created_at: Option<String>,
}

/// 导出任务（M6 F6.3；20 §5.1 GET /api/v1/admin/exports/{taskId}）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ExportTaskData {
    #[serde(default)]
    pub task_id: i64,
    #[serde(default)]
    pub project_id: Option<i64>,
    #[serde(default)]
    pub view_type: String,
    #[serde(default)]
    pub status: String,
    #[serde(default)]
    pub row_count: i64,
    /// 导出进度百分比（0~100；视图 F 可见进度——端侧详设 §3.9）。
    #[serde(default)]
    pub progress: i64,
    /// 进度说明（阶段提示，如 读取中 / 写出中）。
    #[serde(default)]
    pub progress_note: Option<String>,
    #[serde(default)]
    pub file_path: Option<String>,
    #[serde(default)]
    pub error_msg: Option<String>,
    #[serde(default)]
    pub created_at: Option<String>,
    #[serde(default)]
    pub finished_at: Option<String>,
}

/// 导出任务列表（TASK-040；队列视图数据源——P6 视图 F）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ExportTaskListData {
    #[serde(default)]
    pub list: Vec<ExportTaskData>,
    #[serde(default)]
    pub total: i64,
    #[serde(default)]
    pub page: i64,
    #[serde(default)]
    pub size: i64,
}

/// 发起导出的请求体（视图 + 模板键 + 可选扩展列）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ExportRequest {
    pub view: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub template_key: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub optional_columns: Option<Vec<String>>,
}


// ---- admin 族 API 方法（由 api.rs 迁出——P9 职责归位，控制 api.rs 体量） ----

impl ApiClient {
    /// 存储统计（M6 F6.3；20 §5.1 GET /api/v1/admin/stats）。
    ///
    /// 注：服务端该端点为系统管理员全局视图（requiresProject=false），
    /// 故不强制项目头——按需传 project_id 查询单项目。
    pub fn storage_stats(
        &self,
        token: &str,
        project_id: Option<i64>,
    ) -> Result<StorageStatsData> {
        let mut path = format!("{}{}", self.base_url, paths::ADMIN_STATS);
        if let Some(pid) = project_id {
            path.push_str(&format!("?projectId={}", pid));
        }
        let resp: Envelope<StorageStatsData> = self
            .http
            .get(path)
            .bearer_auth(token)
            .send()
            .context("存储统计请求失败")?
            .json()
            .context("存储统计解析失败")?;
        ApiClient::unwrap_data(resp)
    }

    /// 发起资产导出（M6 F6.3；20 §5.1 POST /api/v1/admin/exports）。
    ///
    /// 导出严格按项目过滤，故项目头必填（服务端 requiresProject=true）。
    pub fn create_export(
        &self,
        token: &str,
        project_id: i64,
        request: &ExportRequest,
    ) -> Result<ExportTaskData> {
        self.json_env(
            reqwest::Method::POST,
            // 注：json_env 内部会拼 base_url——此处必须传相对路径。
            // （曾传完整 URL，导致 base_url 被拼两次 → "invalid port number"）
            paths::ADMIN_EXPORTS,
            token,
            project_id,
            request,
        )
    }

    /// 导出任务列表（TASK-040；20 §5.1 GET /api/v1/admin/exports）。
    ///
    /// <p>队列视图数据源（P6 视图 F）——项目内任务按创建时间倒序，含进行中项与进度。
    pub fn list_export_tasks(
        &self,
        token: &str,
        project_id: i64,
        page: i64,
        size: i64,
    ) -> Result<ExportTaskListData> {
        let resp: Envelope<ExportTaskListData> = self
            .http
            .get(format!(
                "{}{}?page={}&size={}",
                self.base_url, paths::ADMIN_EXPORTS, page, size
            ))
            .bearer_auth(token)
            .header("X-Project-Id", project_id.to_string())
            .send()
            .context("导出任务列表请求失败")?
            .json()
            .context("导出任务列表解析失败")?;
        ApiClient::unwrap_data(resp)
    }

    /// 导出任务状态（M6 F6.3；20 §5.1 GET /api/v1/admin/exports/{taskId}）。
    ///
    /// 任务状态为全局查询（requiresProject=false），故不强制项目头。
    pub fn export_status(&self, token: &str, task_id: i64) -> Result<ExportTaskData> {
        let resp: Envelope<ExportTaskData> = self
            .http
            .get(format!("{}{}/{}", self.base_url, paths::ADMIN_EXPORTS, task_id))
            .bearer_auth(token)
            .send()
            .context("导出任务查询失败")?
            .json()
            .context("导出任务解析失败")?;
        ApiClient::unwrap_data(resp)
    }

    /// 导出产物下载（M6 F6.3；20 §5.1 GET /api/v1/admin/exports/{taskId}/file）。
    ///
    /// <p>返回 CSV 字节（服务端带 UTF-8 BOM 与 Content-Disposition attachment）。
    /// <p>任务状态查询为全局查询（requiresProject=false），故不强制项目头。
    pub fn download_export(&self, token: &str, task_id: i64) -> Result<Vec<u8>> {
        let resp = self
            .http
            .get(format!(
                "{}{}/{}/file",
                self.base_url, paths::ADMIN_EXPORTS, task_id
            ))
            .bearer_auth(token)
            .send()
            .context("导出产物下载请求失败")?;
        let status = resp.status();
        if !status.is_success() {
            // 失败响应是 JSON 信封（code/message）——显式解析出错误码，不静默返回空内容
            let text = resp.text().unwrap_or_default();
            let code = serde_json::from_str::<serde_json::Value>(&text)
                .ok()
                .and_then(|v| v.get("code").and_then(|c| c.as_str()).map(String::from))
                .unwrap_or_else(|| status.as_u16().to_string());
            let message = serde_json::from_str::<serde_json::Value>(&text)
                .ok()
                .and_then(|v| v.get("message").and_then(|m| m.as_str()).map(String::from))
                .unwrap_or_else(|| text.clone());
            return Err(anyhow::anyhow!(crate::api::ApiError {
                code,
                message,
            }));
        }
        let bytes = resp.bytes().context("导出产物读取失败")?;
        Ok(bytes.to_vec())
    }

    /// 审计检索（M6 F6.2；20 §5.1 GET /api/v1/admin/audit-logs）。
    pub fn audit_logs(
        &self,
        token: &str,
        page: i64,
        size: i64,
        action: Option<&str>,
    ) -> Result<AuditLogListData> {
        let mut path = format!(
            "{}{}?page={}&size={}",
            self.base_url, paths::ADMIN_AUDIT_LOGS, page, size
        );
        if let Some(a) = action {
            path.push_str(&format!("&action={}", a));
        }
        let resp: Envelope<AuditLogListData> = self
            .http
            .get(path)
            .bearer_auth(token)
            .send()
            .context("审计检索请求失败")?
            .json()
            .context("审计检索解析失败")?;
        ApiClient::unwrap_data(resp)
    }
}