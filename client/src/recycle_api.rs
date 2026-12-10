//! P10 回收站客户端 API（20 §5.1 admin/recycle 族；端侧详设 §3.10 + 原型视图 I）。
//!
//! 由 `admin_api.rs` 按主题拆出（规则 22：控制单体文件体量——admin_api.rs 一度达 810 行超限）。

use crate::api::{ApiClient, Envelope};
use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};

/// 回收站列表路径（20 §5.1）。
pub mod paths {
    /// 回收站列表（20 §5.1；M6 F6.1 P10 回收站视图）。
    pub const ADMIN_RECYCLE: &str = "/api/v1/admin/recycle";
}

// ---- P10 回收站（端侧详设 §3.10 + 原型视图 I；20 §5.1 admin/recycle 族）----

/// 回收站列表请求（M6 F6.1；20 §5.1 GET /api/v1/admin/recycle）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct RecycleQuery {
    /// 项目过滤（空 = 全局视图，仅系统管理员可用）。
    pub project_id: Option<i64>,
    /// 排序（deleted_at 倒序 / name / size）。
    pub sort: Option<String>,
    pub page: i64,
    pub size: i64,
}

/// 回收站列表行（列表项字段：素材名/大类/删除人/删除时间/所属项目）。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct RecycleRow {
    #[serde(default)]
    pub id: i64,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub r#type: String,
    #[serde(default)]
    pub size: i64,
    #[serde(default)]
    pub category_name: Option<String>,
    #[serde(default)]
    pub deleted_by: Option<i64>,
    #[serde(default)]
    pub deleted_by_name: Option<String>,
    #[serde(default)]
    pub deleted_at: Option<String>,
    #[serde(default)]
    pub project_id: Option<i64>,
    #[serde(default)]
    pub project_name: Option<String>,
}

/// 回收站列表响应。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct RecycleListData {
    #[serde(default)]
    pub list: Vec<RecycleRow>,
    #[serde(default)]
    pub total: i64,
    #[serde(default)]
    pub page: i64,
    #[serde(default)]
    pub size: i64,
    /// 视图范围（GLOBAL 全局 / PROJECT 项目级）。
    #[serde(default)]
    pub scope: String,
}

impl ApiClient {
    /// 回收站列表（M6 F6.1；20 §5.1 GET /api/v1/admin/recycle）。
    ///
    /// <p>项目级视图传 project_id；全局视图不传（仅系统管理员可用，服务端 1006 拒绝越权）。
    pub fn list_recycle(&self, token: &str, query: &RecycleQuery) -> Result<RecycleListData> {
        let mut path = format!(
            "{}{}?page={}&size={}",
            self.base_url,
            paths::ADMIN_RECYCLE,
            query.page,
            query.size
        );
        if let Some(pid) = query.project_id {
            path.push_str(&format!("&projectId={}", pid));
        }
        if let Some(sort) = query.sort.as_ref() {
            path.push_str(&format!("&sort={}", sort));
        }
        let resp: Envelope<RecycleListData> = self
            .http
            .get(path)
            .bearer_auth(token)
            .send()
            .context("回收站列表请求失败")?
            .json()
            .context("回收站列表解析失败")?;
        ApiClient::unwrap_data(resp)
    }

    /// 恢复素材（M6 F6.1；20 §5.3 POST /api/v1/assets/{assetId}/restore）。
    pub fn restore_asset(&self, token: &str, project_id: i64, asset_id: i64) -> Result<()> {
        self.json_env_opt::<serde_json::Value, _>(
            reqwest::Method::POST,
            &format!("{}/{}/restore", crate::api::paths::ASSETS, asset_id),
            token,
            project_id,
            &serde_json::json!({}),
        )
    }

    /// 彻底删除（M6 F6.1；20 §5.1 DELETE /api/v1/admin/recycle/{assetId}）。
    ///
    /// <p>confirm=true 为二次确认强制参数——缺失即 2001（服务端拒绝）。
    pub fn purge_asset(
        &self,
        token: &str,
        project_id: i64,
        asset_id: i64,
        confirm: bool,
    ) -> Result<()> {
        let path = format!(
            "{}/{}?projectId={}&confirm={}",
            paths::ADMIN_RECYCLE,
            asset_id,
            project_id,
            confirm
        );
        self.json_env_opt::<serde_json::Value, _>(
            reqwest::Method::DELETE,
            &path,
            token,
            project_id,
            &serde_json::json!({}),
        )
    }
}