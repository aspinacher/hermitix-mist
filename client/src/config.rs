//! 客户端本地配置（TASK-011：本地配置文件外置，缺省引导填写）。
//!
//! 落点：`dirs::config_dir()/hermitix-mist/client.toml`（Windows=%APPDATA%）。
//! 反硬编码纪律（R4 客户端位）：默认地址/端口/超时均为配置值，
//! 文件缺失时以「缺省值创建 + 引导用户填写」，不用代码常量写死业务地址。

use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};
use std::path::PathBuf;

/// mDNS 服务类型（01 §6.3 要点 5：服务名为协议约定代码常量，双端字面一致，不配置化）。
pub const SERVICE_TYPE: &str = "_hermitix._tcp.local.";

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ClientConfig {
    /// 手动指定的服务端地址（mDNS 不可用时的降级路径，01 §6.3 要点 4）
    pub manual_host: String,
    /// 手动指定的服务端端口
    pub manual_port: u16,
    /// 发现失败时的默认地址（连接状态机末位）
    pub default_host: String,
    pub default_port: u16,
    /// 是否启用 mDNS 自动发现（连接状态机首位）
    pub discovery_enabled: bool,
    /// HTTP 超时（毫秒）
    pub timeout_ms: u64,

    // ---- P7 设置项（16 §3.9 P7 行：缓存上限/心跳间隔/并发数/默认服务地址/重名提醒开关）----
    /// 缩略图本地缓存上限（MB）——P7 设置项「缓存上限」。
    #[serde(default = "default_cache_limit_mb")]
    pub cache_limit_mb: u64,
    /// 心跳间隔（秒）——P7 设置项「心跳间隔」（与服务端 server.heartbeat-interval 对齐）。
    #[serde(default = "default_heartbeat_interval_sec")]
    pub heartbeat_interval_sec: u64,
    /// 上传并发数——P7 设置项「并发数」。
    #[serde(default = "default_max_concurrency")]
    pub max_concurrency: u32,
    /// 上传前重名提醒开关——P7 设置项「上传前重名提醒」（M3 方案 A 定稿，可选；关闭时按既定语义自动成新版本）。
    #[serde(default = "default_duplicate_warning_enabled")]
    pub duplicate_name_warning_enabled: bool,

    /// TASK-046：上传大小上限（字节）——端侧详设 §3.7 校验三连「大小上限（拒绝档，行内报错含上限值）」。
    ///
    /// <p>与服务端 `upload.max-file-size` 同口径（默认 5 GB）；超限在**本地预检**即拒绝，
    /// 不等服务端往返，且报错含上限值。
    #[serde(default = "default_upload_max_file_size")]
    pub upload_max_file_size: u64,
    /// TASK-052：本地上传元数据保留期（天）。
    ///
    /// <p>端侧详设 §3.5 未规定本地元数据保留期（§3.9 的 180 天是**服务端回收站**，不串用）——
    /// 断点续传价值随时间快速衰减（用户多半当日续），故取 7 天为缺省；过期即清理。
    #[serde(default = "default_upload_meta_retention_days")]
    pub upload_meta_retention_days: u32,
    /// 传输失败重试上限（次数外置——工程规范「处理失败重试（次数外置），超限标记失败」）。
    ///
    /// <p>端侧详设 §3.5 状态集「失败-重试 n/3」与 §3.7「失败重试 3 次上限后转手动」；
    /// 默认 3。
    #[serde(default = "default_transfer_retry_limit")]
    pub transfer_retry_limit: i32,
}

/// P7 设置项缺省值（独立函数以便 serde(default) 引用）。
fn default_cache_limit_mb() -> u64 {
    512
}
fn default_heartbeat_interval_sec() -> u64 {
    30
}
fn default_max_concurrency() -> u32 {
    3
}
fn default_duplicate_warning_enabled() -> bool {
    true
}
fn default_transfer_retry_limit() -> i32 {
    3
}

fn default_upload_max_file_size() -> u64 {
    // 5 GB——与服务端 upload.max-file-size 缺省一致（5368709120）
    5_368_709_120
}

fn default_upload_meta_retention_days() -> u32 {
    // 7 天：覆盖跨重启/跨日的续传需求，又防本地元数据无限累积
    7
}

impl Default for ClientConfig {
    fn default() -> Self {
        Self {
            manual_host: "127.0.0.1".to_string(),
            manual_port: 8760,
            default_host: "127.0.0.1".to_string(),
            default_port: 8760,
            discovery_enabled: true,
            timeout_ms: 10_000,
            cache_limit_mb: default_cache_limit_mb(),
            heartbeat_interval_sec: default_heartbeat_interval_sec(),
            max_concurrency: default_max_concurrency(),
            duplicate_name_warning_enabled: default_duplicate_warning_enabled(),
            upload_max_file_size: default_upload_max_file_size(),
            upload_meta_retention_days: default_upload_meta_retention_days(),
            transfer_retry_limit: default_transfer_retry_limit(),
        }
    }
}

impl ClientConfig {
    /// 配置文件路径（不存在时返回目标路径供创建）。
    pub fn config_path() -> Result<PathBuf> {
        let dir = dirs::config_dir()
            .context("无法解析系统配置目录")?
            .join("hermitix-mist");
        Ok(dir.join("client.toml"))
    }

    /// 加载配置：存在则读，缺失则以缺省值落盘（TASK-011 缺省引导填写）。
    pub fn load_or_create() -> Result<Self> {
        let path = Self::config_path()?;
        if path.exists() {
            let text = std::fs::read_to_string(&path)
                .with_context(|| format!("读取配置失败: {}", path.display()))?;
            let cfg: ClientConfig = toml::from_str(&text).context("配置解析失败（TOML）")?;
            return Ok(cfg);
        }
        let cfg = Self::default();
        cfg.save()?;
        Ok(cfg)
    }

    /// 保存配置（父目录不存在时创建）。
    pub fn save(&self) -> Result<()> {
        let path = Self::config_path()?;
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent)
                .with_context(|| format!("创建配置目录失败: {}", parent.display()))?;
        }
        let text = toml::to_string_pretty(self).context("配置序列化失败")?;
        std::fs::write(&path, text).with_context(|| format!("写入配置失败: {}", path.display()))?;
        Ok(())
    }

    /// 保存后返回新配置（设置界面提交用）。
    ///
    /// <p>参数用 ConfigPatch 结构体承载而非长参数列表——P7 设置项会随版本增加，
    /// 长参数列表每次新增一项都要改所有调用方。
    pub fn updated(&self, patch: ConfigPatch) -> Self {
        Self {
            manual_host: patch.manual_host,
            manual_port: patch.manual_port,
            default_host: patch.default_host,
            default_port: patch.default_port,
            discovery_enabled: patch.discovery_enabled,
            timeout_ms: patch.timeout_ms,
            cache_limit_mb: patch.cache_limit_mb,
            heartbeat_interval_sec: patch.heartbeat_interval_sec,
            max_concurrency: patch.max_concurrency,
            duplicate_name_warning_enabled: patch.duplicate_name_warning_enabled,
            upload_max_file_size: patch.upload_max_file_size,
            upload_meta_retention_days: patch.upload_meta_retention_days,
            transfer_retry_limit: patch.transfer_retry_limit,
        }
    }
}

/// 配置补丁（P7 设置界面提交的一组值）。
///
/// <p>字段均为必填——设置界面提交的是「完整的一组配置值」而非增量 diff，
/// 避免部分更新时的合并语义歧义（缺项即回落到设置界面加载时的原值）。
#[derive(Debug, Clone)]
pub struct ConfigPatch {
    pub manual_host: String,
    pub manual_port: u16,
    pub default_host: String,
    pub default_port: u16,
    pub discovery_enabled: bool,
    pub timeout_ms: u64,
    pub cache_limit_mb: u64,
    pub heartbeat_interval_sec: u64,
    pub max_concurrency: u32,
    pub duplicate_name_warning_enabled: bool,
    pub upload_max_file_size: u64,
    pub upload_meta_retention_days: u32,
    pub transfer_retry_limit: i32,
}

impl ConfigPatch {
    /// 从当前配置生成补丁（设置界面打开时的初值）。
    pub fn from_config(cfg: &ClientConfig) -> Self {
        Self {
            manual_host: cfg.manual_host.clone(),
            manual_port: cfg.manual_port,
            default_host: cfg.default_host.clone(),
            default_port: cfg.default_port,
            discovery_enabled: cfg.discovery_enabled,
            timeout_ms: cfg.timeout_ms,
            cache_limit_mb: cfg.cache_limit_mb,
            heartbeat_interval_sec: cfg.heartbeat_interval_sec,
            max_concurrency: cfg.max_concurrency,
            duplicate_name_warning_enabled: cfg.duplicate_name_warning_enabled,
            upload_max_file_size: cfg.upload_max_file_size,
            upload_meta_retention_days: cfg.upload_meta_retention_days,
            transfer_retry_limit: cfg.transfer_retry_limit,
        }
    }
}
#[cfg(test)]
mod tests {
    use super::*;

    /// 造一份完整补丁。
    fn patch() -> ConfigPatch {
        ConfigPatch {
            manual_host: "10.0.0.1".into(),
            manual_port: 8761,
            default_host: "10.0.0.2".into(),
            default_port: 8762,
            discovery_enabled: false,
            timeout_ms: 8000,
            cache_limit_mb: 256,
            heartbeat_interval_sec: 15,
            max_concurrency: 5,
            duplicate_name_warning_enabled: false,
            upload_max_file_size: 5_368_709_120,
            upload_meta_retention_days: 7,
            transfer_retry_limit: 3,
        }
    }

    #[test]
    fn updated_applies_all_p7_fields() {
        // 正例：P7 五项 + 连接配置全部被补丁覆盖
        let cfg = ClientConfig::default().updated(patch());
        assert_eq!(cfg.cache_limit_mb, 256);
        assert_eq!(cfg.heartbeat_interval_sec, 15);
        assert_eq!(cfg.max_concurrency, 5);
        assert!(!cfg.duplicate_name_warning_enabled);
        assert_eq!(cfg.default_host, "10.0.0.2");
        assert_eq!(cfg.default_port, 8762);
        assert!(!cfg.discovery_enabled);
    }

    #[test]
    fn patch_from_config_roundtrips() {
        // 正例：from_config + updated 往返保值（设置界面初值语义）
        let original = ClientConfig::default().updated(patch());
        let round = original.updated(ConfigPatch::from_config(&original));
        assert_eq!(round.cache_limit_mb, original.cache_limit_mb);
        assert_eq!(round.heartbeat_interval_sec, original.heartbeat_interval_sec);
        assert_eq!(round.max_concurrency, original.max_concurrency);
        assert_eq!(round.duplicate_name_warning_enabled, original.duplicate_name_warning_enabled);
        assert_eq!(round.default_host, original.default_host);
        assert_eq!(round.default_port, original.default_port);
    }

    #[test]
    fn legacy_config_file_parses_with_defaults() {
        // 正例：旧配置文件（无 P7 新字段）仍可解析——新字段走 serde 默认值（向后兼容）
        let legacy = "manual_host = \"10.0.0.9\"\nmanual_port = 18760\ndefault_host = \"127.0.0.1\"\ndefault_port = 8760\ndiscovery_enabled = true\ntimeout_ms = 10000\n";
        let cfg: ClientConfig = toml::from_str(legacy).expect("旧配置应可解析");
        assert_eq!(cfg.manual_host, "10.0.0.9");
        // 反例边界：缺 P7 字段时取默认值而非报错
        assert_eq!(cfg.cache_limit_mb, default_cache_limit_mb());
        assert_eq!(cfg.heartbeat_interval_sec, default_heartbeat_interval_sec());
        assert_eq!(cfg.max_concurrency, default_max_concurrency());
        assert!(cfg.duplicate_name_warning_enabled);
    }
}