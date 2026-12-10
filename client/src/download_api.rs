//! 素材下载客户端 API（M3 F3.4；20 §5.3 binary/content/batch 族）。
//!
//! 由 `api.rs` 按主题拆出（规则 22：控制单体文件体量——api.rs 一度达 833 行超限）。

use crate::api::{paths, ApiClient, ApiError};
use anyhow::{Context, Result};


/// 从错误响应体解析信封错误码（失败响应是 JSON 信封——不静默丢码）。
pub fn parse_envelope_code(text: &str) -> String {
    serde_json::from_str::<serde_json::Value>(text)
        .ok()
        .and_then(|v| v.get("code").and_then(|c| c.as_str()).map(String::from))
        .unwrap_or_else(|| "unknown".to_string())
}

/// 从错误响应体解析信封错误消息（回退为原始响应片段——不静默）。
pub fn parse_envelope_message(text: &str) -> String {
    serde_json::from_str::<serde_json::Value>(text)
        .ok()
        .and_then(|v| v.get("message").and_then(|m| m.as_str()).map(String::from))
        .unwrap_or_else(|| {
            let head: String = text.chars().take(200).collect();
            head
        })
}

impl ApiClient {
    /// 下载素材当前版本内容（M3 F3.4；20 §5.3 GET /api/v1/assets/{assetId}/binary）。
    ///
    /// <p>返回二进制内容字节（服务端流式返回，客户端整体接收落盘）。
    pub fn download_asset_binary(&self, token: &str, project_id: i64, asset_id: i64) -> Result<Vec<u8>> {
        let resp = self
            .http
            .get(format!("{}{}/{}/binary", self.base_url, paths::ASSETS, asset_id))
            .bearer_auth(token)
            .header("X-Project-Id", project_id.to_string())
            .send()
            .context("素材下载请求失败")?;
        let status = resp.status();
        if !status.is_success() {
            let text = resp.text().unwrap_or_default();
            return Err(anyhow::anyhow!(ApiError {
                code: parse_envelope_code(&text),
                message: parse_envelope_message(&text),
            }));
        }
        let bytes = resp.bytes().context("素材下载内容读取失败")?;
        Ok(bytes.to_vec())
    }

    /// 批量打包下载——带下载进度回调（分块接收，队列进度可见）。
    ///
    /// <p>注：reqwest blocking 的 Response 实现 std::io::Read（非 async chunk）——
    /// 故按 64KB 缓冲逐块读取并回调进度。
    pub fn download_batch_zip_with_progress<F>(
        &self,
        token: &str,
        project_id: i64,
        asset_ids: &[i64],
        mut on_progress: F,
    ) -> Result<Vec<u8>>
    where
        F: FnMut(u64, u64),
    {
        use std::io::Read;
        let body = serde_json::json!({ "asset_ids": asset_ids });
        let mut resp = self
            .http
            .post(format!("{}{}", self.base_url, paths::DOWNLOADS_BATCH))
            .bearer_auth(token)
            .header("X-Project-Id", project_id.to_string())
            .json(&body)
            .send()
            .context("批量下载请求失败")?;
        let status = resp.status();
        if !status.is_success() {
            let text = resp.text().unwrap_or_default();
            return Err(anyhow::anyhow!(ApiError {
                code: parse_envelope_code(&text),
                message: parse_envelope_message(&text),
            }));
        }
        let total = resp.content_length().unwrap_or(0);
        let mut buf: Vec<u8> = Vec::new();
        let mut received: u64 = 0;
        let mut chunk = [0u8; 64 * 1024];
        loop {
            let n = resp.read(&mut chunk).context("批量下载内容读取失败")?;
            if n == 0 {
                break;
            }
            received += n as u64;
            buf.extend_from_slice(&chunk[..n]);
            on_progress(received, total);
        }
        Ok(buf)
    }
}
