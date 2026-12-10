//! 统一信封与错误诊断（20 §四 统一信封 `{code,message,data}`；TASK-062）。
//!
//! 由 `api.rs` 按主题拆出（规则 22：代码文件 ≤800 行——api.rs 一度达 782 行接近硬限）。
//!
//! 本模块只放**契约层**的东西：信封结构、业务错误类型、响应解析与**可诊断**错误构造；
//! 具体端点调用仍在 `api.rs`。`api.rs` 以 `pub use` 重导出 `Envelope`/`ApiError`，
//! **既有调用点零改动**。

use anyhow::Result;
use serde::{Deserialize, Serialize};

/// 统一响应信封（20 §4 成功/失败同构）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Envelope<T> {
    pub code: String,
    pub message: String,
    pub data: Option<T>,
}

/// API 错误（业务错误码 + 服务端 message——非 HTTP 传输错误）。
#[derive(Debug, Clone)]
pub struct ApiError {
    pub code: String,
    pub message: String,
}

impl std::fmt::Display for ApiError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "[{}] {}", self.code, self.message)
    }
}

/// 解析标准信封文本（TASK-061：可测的纯函数）。
///
/// <p>非标准信封时给出**可诊断**错误：含 HTTP 状态码、serde 失败原因、响应片段（前 120 字）——
/// 此前统一报「XX 响应解析失败」，既无 HTTP 状态也无响应内容，问题一眼不可诊断。
pub fn parse_envelope_text<T: serde::de::DeserializeOwned>(
    text: &str,
    status: u16,
    what: &str,
) -> Result<Envelope<T>> {
    match serde_json::from_str::<Envelope<T>>(text) {
        Ok(env) => Ok(env),
        Err(e) => Err(anyhow::anyhow!(
            "{} 响应非标准信封（HTTP {}）：{}｜响应片段：{}",
            what,
            status,
            e,
            preview_body(text)
        )),
    }
}

/// 响应片段预览（最多 120 字；压缩空白，便于日志与错误提示阅读）。
pub fn preview_body(text: &str) -> String {
    let flat = text.split_whitespace().collect::<Vec<_>>().join(" ");
    if flat.chars().count() > 120 {
        let head: String = flat.chars().take(120).collect();
        format!("{}…", head)
    } else {
        flat
    }
}

/// 读取响应体并解析标准信封（TASK-061：集中入口；客户端为 blocking 客户端，故同步实现）。
pub fn parse_envelope<T: serde::de::DeserializeOwned>(
    resp: reqwest::blocking::Response,
    what: &str,
) -> Result<Envelope<T>> {
    let status = resp.status().as_u16();
    let text = resp
        .text()
        .map_err(|e| anyhow::anyhow!("{} 响应读取失败（HTTP {}）：{}", what, status, e))?;
    parse_envelope_text(&text, status, what)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 保活 data（fixture 用；与 api.rs 的 PingData 同构）。
    #[derive(Debug, Clone, Serialize, Deserialize)]
    struct PingFixture {
        server_time: String,
        token_expire_at: String,
        heartbeat_interval: u32,
    }

    #[test]
    fn parse_envelope_text_accepts_standard_envelope() {
        // 正例：标准信封 → 正常解析（既有行为不变）
        let json = "{\"code\":\"0\",\"message\":\"ok\",\"data\":{\"server_time\":\"t\",\"token_expire_at\":\"e\",\"heartbeat_interval\":30}}";
        let env: Envelope<PingFixture> = parse_envelope_text(json, 200, "保活响应").expect("标准信封应解析成功");
        assert_eq!(env.code, "0");
    }

    #[test]
    fn parse_envelope_text_reports_status_and_snippet() {
        // 反例：非标准信封 → 错误须含**HTTP 状态**与**响应片段**（TASK-061 可诊断性要求）
        let body = "404 Not Found: /api/v1/not-exist";
        let err = parse_envelope_text::<PingFixture>(body, 404, "保活响应")
            .expect_err("非标准信封应报错");
        let msg = format!("{}", err);
        assert!(msg.contains("404"), "错误应含 HTTP 状态码: {}", msg);
        assert!(msg.contains("非标准信封"), "错误应说明响应非标准信封: {}", msg);
        assert!(msg.contains("404 Not Found"), "错误应含响应片段: {}", msg);
    }

    #[test]
    fn preview_body_truncates_and_flattens() {
        // 反例：超长片段须截断（防刷屏）；空白须压缩
        let long = "x".repeat(500);
        let p = preview_body(&long);
        assert!(p.chars().count() <= 121, "片段应截断到 120 字 + 省略号，实际 {}", p.chars().count());
        assert_eq!(preview_body("  a\n b  "), "a b");
    }
}
