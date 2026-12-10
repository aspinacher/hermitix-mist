//! 客户端流程层（TASK-012 UI 接线的可测内核）。
//!
//! 纯逻辑+IO 薄封装：状态机目标解析（mDNS>手动>默认）、登录/保活/版本检查三流程。
//! gpui UI 层（main.rs）只做「按钮→flows→状态迁移→重渲染」的胶水，
//! 因此流程正确性在本模块单测内断言（IO 失败路径用真实网络栈行为，非 mock）。

use crate::api::{ApiClient, ApiError, LoginData, PingData, VersionData, UploadCompleteData};
use crate::config::ClientConfig;
use crate::discovery;
use crate::state::{ConnSource, VersionHint};
use std::time::Duration;
use anyhow::Context;

/// mDNS 发现阶段超时（连接状态机首位的探测窗口；常量属流程参数非业务配置）。
pub const DISCOVERY_TIMEOUT: Duration = Duration::from_millis(1500);

/// 连接目标解析：按优先序产出首个可达尝试目标。
/// 返回 None 表示三级均不可用（discovery 关闭且手动/默认地址探测失败之外——
/// 实际探测在 IO 层；本函数只做静态优先序推导，地址连通性由调用方尝试）。
pub fn resolve_target(cfg: &ClientConfig) -> (ConnSource, String) {
    if cfg.discovery_enabled {
        match discovery::discover(DISCOVERY_TIMEOUT) {
            Ok(Some(server)) => (
                ConnSource::Discovery,
                format!("{}:{}", server.host, server.port),
            ),
            _ => (
                ConnSource::Manual,
                format!("{}:{}", cfg.manual_host, cfg.manual_port),
            ),
        }
    } else {
        (
            ConnSource::Manual,
            format!("{}:{}", cfg.manual_host, cfg.manual_port),
        )
    }
}

/// 默认地址目标（状态机末位）。
pub fn default_target(cfg: &ClientConfig) -> (ConnSource, String) {
    (
        ConnSource::Default,
        format!("{}:{}", cfg.default_host, cfg.default_port),
    )
}

/// 登录流程（20 §4.1）。
pub fn login(
    base_addr: &str,
    timeout_ms: u64,
    username: &str,
    password: &str,
) -> Result<LoginData, ApiError> {
    let client = ApiClient::new(base_addr.to_string(), timeout_ms)
        .map_err(|e| ApiError {
            code: "transport".to_string(),
            message: e.to_string(),
        })?;
    client
        .login(username, password, "hermitix-mist-client/0.1.0")
        .map_err(to_api_error)
}

#[allow(dead_code)] // M0：心跳续期按钮未接线（登录成功后周期调用属 M1 打磨项）
/// 保活续期流程（20 §4.4）。
pub fn ping(base_addr: &str, timeout_ms: u64, token: &str) -> Result<PingData, ApiError> {
    let client = ApiClient::new(base_addr.to_string(), timeout_ms).map_err(|e| ApiError {
        code: "transport".to_string(),
        message: e.to_string(),
    })?;
    client.ping(token).map_err(to_api_error)
}

/// 版本检查流程（20 §4.5）→ VersionHint 提示位（提示不阻断）。
pub fn version_check(base_addr: &str, timeout_ms: u64) -> Result<VersionHint, ApiError> {
    let client = ApiClient::new(base_addr.to_string(), timeout_ms).map_err(|e| ApiError {
        code: "transport".to_string(),
        message: e.to_string(),
    })?;
    client.version().map_err(to_api_error).map(version_hint_from)
}

/// VersionData → VersionHint（update_available 判定：current != 本地客户端版本）。
pub fn version_hint_from(v: VersionData) -> VersionHint {
    // 先读字段后移动（E0382 教训：移动前完成比较）
    let update_available = v.current_version != crate::CLIENT_VERSION;
    let current = Some(v.current_version);
    VersionHint {
        current,
        min_compatible: Some(v.min_compatible_version),
        download_url: Some(v.download_url),
        update_available,
    }
}

fn to_api_error(e: anyhow::Error) -> ApiError {
    // ApiClient 业务错误以 ApiError 形态在 anyhow 链中；直接向下取回
    e.downcast::<ApiError>()
        .map(|b| ApiError {
            code: b.code.clone(),
            message: b.message.clone(),
        })
        .unwrap_or_else(|e| ApiError {
            code: "transport".to_string(),
            // {:#} 输出完整 anyhow 链（顶层 context + 底层原因）——诊断用
            message: format!("请求失败（网络/解析）：{:#}", e),
        })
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
    fn resolve_target_skips_discovery_when_disabled() {
        let c = cfg(false, ("10.0.0.9", 8000), ("127.0.0.1", 8760));
        let (src, addr) = resolve_target(&c);
        assert_eq!(src, ConnSource::Manual);
        assert_eq!(addr, "10.0.0.9:8000");
    }

    #[test]
    fn default_target_is_last_resort() {
        let c = cfg(true, ("10.0.0.9", 8000), ("127.0.0.1", 8760));
        let (src, addr) = default_target(&c);
        assert_eq!(src, ConnSource::Default);
        assert_eq!(addr, "127.0.0.1:8760");
    }

    #[test]
    fn version_hint_update_available_when_differs() {
        let v = VersionData {
            current_version: "9.9.9".to_string(),
            min_compatible_version: "1.0.0".to_string(),
            download_url: "http://x/dist".to_string(),
            checksum: None,
        };
        let hint = version_hint_from(v);
        assert!(hint.update_available, "服务端版本 != 客户端常量 → 提示位真");
        assert_eq!(hint.current.as_deref(), Some("9.9.9"));
        let v2 = VersionData {
            current_version: crate::CLIENT_VERSION.to_string(),
            min_compatible_version: crate::CLIENT_VERSION.to_string(),
            download_url: "http://x/dist".to_string(),
            checksum: None,
        };
        assert!(!version_hint_from(v2).update_available, "同版本不提示");
    }

    #[test]
    fn login_flow_unreachable_returns_transport_error() {
        // 19001 无监听：真实连接拒绝 → 错误码 transport（不 panic、不 mock）
        let err = login("http://127.0.0.1:19001", 2000, "u", "p").unwrap_err();
        assert_eq!(err.code, "transport");
    }

    #[test]
    fn version_check_unreachable_returns_error() {
        let err = version_check("http://127.0.0.1:19001", 2000).unwrap_err();
        assert_eq!(err.code, "transport");
    }
}
#[test]
#[ignore = "live e2e: needs dev01 server (TASK-013 evidence run)"]
fn live_e2e_login_ping() {
    // dev01 测试机地址与 smoke 账号**从环境变量读取**（不硬编码：公开仓会暴露内网地址与口令）。
    let base = std::env::var("HERMITIX_DEV01_BASE")
        .unwrap_or_else(|_| "http://127.0.0.1:18760".to_string());
    let <SMOKE_USER> = std::env::var("HERMITIX_SMOKE_USER").unwrap_or_default();
    let smoke_pass = std::env::var("HERMITIX_SMOKE_PASSWORD").unwrap_or_default();
    let v = version_check(&base, 10_000).expect("version check failed");
    println!("[live-e2e] version current={}", v.current.clone().unwrap_or_default());
    if <SMOKE_USER>.is_empty() || smoke_pass.is_empty() {
        eprintln!("[smoke] 未设置 HERMITIX_SMOKE_USER / HERMITIX_SMOKE_PASSWORD，跳过登录相关用例");
        return;
    }
    let d = login(&base, 10_000, &<SMOKE_USER>, &smoke_pass).expect("login failed");
    println!("[live-e2e] login ok user={} role={}", d.user.username, d.user.global_role);
    assert!(d.token.len() == 64, "token must be 64 hex");
    let p = ping(&base, 10_000, &d.token).expect("ping failed");
    println!("[live-e2e] ping ok heartbeat={} expire={}", p.heartbeat_interval, p.token_expire_at);
    assert_eq!(p.heartbeat_interval, 30);
}
#[test]
#[ignore = "live e2e: mDNS discovery visibility probe (TASK-013 evidence)"]
fn live_e2e_discovery_probe() {
    // 从本机（10.110.110.0/24）浏览 _hermitix._tcp.local.，看 dev01（10.110.120.0/24）服务是否组播可达
    match crate::discovery::discover(std::time::Duration::from_millis(2500)) {
        Ok(Some(s)) => println!(
"[live-e2e] mDNS DISCOVERED: {}:{} instance={}",
s.host, s.port, s.instance
),
        Ok(None) => println!("[live-e2e] mDNS NOT reachable from this subnet (cross-subnet multicast) -> manual fallback path"),
        Err(e) => println!("[live-e2e] mDNS browse error: {}", e),
    }
}

// ---------------- TASK-025：M1 业务流程（项目/素材/版本/锁/审核） ----------------

/// 项目列表流程：拉取并转为 UI 快照（项目切换器数据源）。
pub fn list_projects_flow(
    base_addr: &str,
    timeout_ms: u64,
    token: &str,
) -> Result<Vec<crate::state::ProjectItem>, ApiError> {
    let client = ApiClient::new(base_addr.to_string(), timeout_ms).map_err(to_api_error)?;
    let data = client.list_projects(token).map_err(to_api_error)?;
    Ok(data
        .list
        .iter()
        .map(|p| crate::state::ProjectItem {
            id: p.id,
            name: p.name.clone(),
        })
        .collect())
}

/// 素材列表流程：分页拉取并转 UI 快照。
pub fn list_assets_flow(
    base_addr: &str,
    timeout_ms: u64,
    token: &str,
    project_id: i64,
    page: i64,
    status: Option<&str>,
) -> Result<(Vec<crate::state::AssetItem>, i64), ApiError> {
    let client = ApiClient::new(base_addr.to_string(), timeout_ms).map_err(to_api_error)?;
    let data = client
        .list_assets(token, project_id, page, 20, status)
        .map_err(to_api_error)?;
    let items = data
        .list
        .iter()
        .map(|a| crate::state::AssetItem {
            id: a.id,
            name: a.name.clone(),
            status: a.status.clone(),
            size: a.size.unwrap_or(0),
        })
        .collect();
    Ok((items, data.total))
}

/// 版本面板流程：拉取选中素材的版本历史。
pub fn list_versions_flow(
    base_addr: &str,
    timeout_ms: u64,
    token: &str,
    project_id: i64,
    asset_id: i64,
) -> Result<(Vec<crate::state::VersionItem>, Option<i64>), ApiError> {
    let client = ApiClient::new(base_addr.to_string(), timeout_ms).map_err(to_api_error)?;
    let data = client
        .list_versions(token, project_id, asset_id)
        .map_err(to_api_error)?;
    let items = data
        .list
        .iter()
        .map(|v| crate::state::VersionItem {
            version_no: v.version_no,
            status: v.status.clone(),
            change_type: v.change_type.clone(),
        })
        .collect();
    Ok((items, data.current_version_id))
}

/// 锁定流程（操作位：锁定）。
pub fn lock_flow(base_addr: &str, timeout_ms: u64, token: &str, project_id: i64, asset_id: i64) -> Result<(), ApiError> {
    let client = ApiClient::new(base_addr.to_string(), timeout_ms).map_err(to_api_error)?;
    client.lock_asset(token, project_id, asset_id).map_err(to_api_error)
}

/// 解锁流程（操作位：解锁）。
pub fn unlock_flow(base_addr: &str, timeout_ms: u64, token: &str, project_id: i64, asset_id: i64) -> Result<(), ApiError> {
    let client = ApiClient::new(base_addr.to_string(), timeout_ms).map_err(to_api_error)?;
    client.unlock_asset(token, project_id, asset_id).map_err(to_api_error)
}

/// 审核提交流程（操作位：通过/退回）。
pub fn review_flow(
    base_addr: &str,
    timeout_ms: u64,
    token: &str,
    project_id: i64,
    asset_id: i64,
    version_no: i64,
    result: &str,
    comment: Option<&str>,
    annotations: Option<&str>,
) -> Result<(), ApiError> {
    let client = ApiClient::new(base_addr.to_string(), timeout_ms).map_err(to_api_error)?;
    client
        .submit_review(token, project_id, asset_id, version_no, result, comment, annotations)
        .map_err(to_api_error)
}

// ---------------- TASK-025 续轮：上传流程（SHA-256 计算 + 预检分流 + 分块循环 + 完成） ----------------

/// 本地文件 SHA-256（16KB 缓冲流式读取，避免大文件整读内存）。
pub fn sha256_file(path: &std::path::Path) -> anyhow::Result<String> {
    use sha2::{Digest, Sha256};
    let mut file = std::fs::File::open(path).context("文件打开失败")?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 16 * 1024];
    loop {
        let n = std::io::Read::read(&mut file, &mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(format!("{:x}", hasher.finalize()))
}

/// 上传一步（预检→按 total_chunks 分块循环→完成）；回调上报进度（0~1）。
pub fn upload_file_flow(
    base_addr: &str,
    timeout_ms: u64,
    token: &str,
    project_id: i64,
    category_id: i64,
    path: &std::path::Path,
    progress: impl FnMut(f64),
) -> Result<UploadCompleteData, ApiError> {
    // TASK-044：本封装不展示重名提醒（告知性，可选——端侧详设 §3.7 / P7 开关默认关闭语义）
    upload_file_flow_with_notice(base_addr, timeout_ms, token, project_id, category_id, path,
        progress, &mut |_| {}, &mut |_| true, &mut |_| true, None, &mut |_, _, _| {})
}

/// 上传一步——带重名提醒回调（TASK-044：预检命中同名时回调告知文案，不阻断上传）。
/// 上传一步——含大小上限校验与命名警告确认（生产入口：P5 上传向导）。
///
/// <p>TASK-046：大小上限本地拒绝（报错含上限值）；命名警告进入「警告但继续」确认态
///（端侧详设 §3.7 校验三连）。
pub fn upload_file_flow_checked(
    base_addr: &str,
    timeout_ms: u64,
    token: &str,
    project_id: i64,
    category_id: i64,
    path: &std::path::Path,
    max_bytes: Option<u64>,
    progress: impl FnMut(f64),
    notice: &mut dyn FnMut(String),
    confirm: &mut dyn FnMut(&[String]) -> bool,
    precheck: &mut dyn FnMut(&crate::upload_precheck::PrecheckResult) -> bool,
    // TASK-056：分块位图回传（服务端 get_task 回显的已收块位图）。
    bitmap: &mut dyn FnMut(&str, i64, i64),
) -> Result<UploadCompleteData, ApiError> {
    validate_upload_file_with_limits(path, max_bytes).map_err(|reason| ApiError {
        code: "local".to_string(),
        message: reason,
    })?;
    upload_file_flow_with_notice(base_addr, timeout_ms, token, project_id, category_id, path,
        progress, notice, confirm, precheck, max_bytes, bitmap)
}

pub fn upload_file_flow_with_notice(
    base_addr: &str,
    timeout_ms: u64,
    token: &str,
    project_id: i64,
    category_id: i64,
    path: &std::path::Path,
    mut progress: impl FnMut(f64),
    notice: &mut dyn FnMut(String),
    confirm: &mut dyn FnMut(&[String]) -> bool,
    precheck: &mut dyn FnMut(&crate::upload_precheck::PrecheckResult) -> bool,
    max_bytes: Option<u64>,
    // TASK-056：分块位图回传（服务端 get_task 回显的已收块位图——用于队列项「已收块可视化」）。
    bitmap: &mut dyn FnMut(&str, i64, i64),
) -> Result<UploadCompleteData, ApiError> {
    let client = ApiClient::new(base_addr.to_string(), timeout_ms).map_err(to_api_error)?;
    // 本地校验（0 字节/zip/路径穿越/大小上限）由 checked 入口完成
    // TASK-048：本地 SHA-256 预计算耗时（对齐 16 §3.7 / 原型 视图 E「SHA-256 已完成 0.6s」）
    let hash_started = std::time::Instant::now();
    let sha = sha256_file(path).map_err(|e| ApiError {
        code: "local".into(),
        message: e.to_string(),
    })?;
    let size = std::fs::metadata(path)
        .map(|m| m.len() as i64)
        .map_err(|e| ApiError {
            code: "local".into(),
            message: e.to_string(),
        })?;
    let hash_ms = hash_started.elapsed().as_millis() as u64;
    let name = path
        .file_name()
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_else(|| "unnamed".into());
    let init = client
        .upload_init(token, project_id, category_id, &name, &sha, size)
        .map_err(to_api_error)?;
    // TASK-046：命名警告进入「警告但继续」确认态（端侧详设 §3.7：警告档可继续，
    // 但需用户显式确认）——未确认则中止上传，不静默继续。
    if let Some(ws) = init.warnings.as_ref() {
        if !ws.is_empty() {
            for w in ws {
                notice(format!("⚠ {}", w));
            }
            if !confirm(ws) {
                return Err(ApiError {
                    code: "local".into(),
                    message: format!("命名警告未确认，已取消上传（{} 条）", ws.len()),
                });
            }
        }
    }
    // TASK-044：重名提醒（告知性，不阻断）
    if let Some(dup) = init.duplicate.as_ref() {
        notice(format!(
            "同目录已存在素材「{}」，本次上传将生成新版本 v{}",
            dup.asset_name, dup.next_version_no
        ));
    }
    // TASK-049：写本地元数据（重启后可恢复为「暂停-待续传」——16 §3.5；**不含凭据**）
    if let Some(task_id) = init.task_id {
        let _ = crate::upload_resume::save_meta(&crate::upload_resume::UploadMeta {
            file_name: name.clone(),
            path: path.to_string_lossy().to_string(),
            sha256: sha.clone(),
            project_id,
            category_id,
            task_id,
            total_chunks: init.total_chunks.unwrap_or(0),
            received_chunks: init.received_chunks.unwrap_or(0),
            chunk_bitmap_b64: init.chunk_bitmap_b64.clone().unwrap_or_default(),
            updated_at_ms: std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_millis() as u64)
                .unwrap_or(0),
        });
    }
    // TASK-047：预检结果分区——把预检结论交给 UI 展示（原型视图 E），用户确认后继续
    {
        let pr = crate::upload_precheck::PrecheckResult {
            file_name: name.clone(),
            file_size: size as u64,
            hash_ms,
            instant_hit: init.instant == Some(true),
            instant_version_no: init.version_no.unwrap_or(0),
            duplicate_name: init.duplicate.as_ref().map(|d| d.asset_name.clone()),
            duplicate_next_version: init
                .duplicate
                .as_ref()
                .map(|d| d.next_version_no)
                .unwrap_or(0),
            name_warnings: init.warnings.clone().unwrap_or_default(),
            size_limit: max_bytes,
            size_ok: max_bytes.map(|m| (size as u64) <= m).unwrap_or(true),
            zip_ok: true,
            category_name: None,
            local_reject: None,
        };
        if !precheck(&pr) {
            return Err(ApiError {
                code: "local".into(),
                message: "用户取消（预检结果未确认）".into(),
            });
        }
    }
    // TASK-045：秒传命中——服务端**已在预检内落库**，直接返回完成数据；
    // 绝不能再调 complete（否则同一内容会重复落一个版本）
    // TASK-049：秒传命中 → 已在服务端落库，清除本地元数据（不留垃圾）
    if init.instant == Some(true) {
        if let Some(task_id) = init.task_id {
            crate::upload_resume::remove_meta(task_id);
        }
        progress(1.0);
        return Ok(UploadCompleteData {
            asset_id: init.asset_id.unwrap_or_default(),
            version_id: init.version_id.unwrap_or_default(),
            blob_id: init.blob_id,
            sha256: init.sha256.clone().unwrap_or_default(),
            version_no: init.version_no,
            is_new_version: init.is_new_version,
        });
    }

    let task_id = init
        .task_id
        .ok_or_else(|| ApiError {
            code: "local".into(),
            message: "上传预检未返回任务句柄".into(),
        })?;
    let task_status = init.status.clone().unwrap_or_default();
    let task_size = init.size.unwrap_or(size);
    let task_total_chunks = init.total_chunks.unwrap_or(1);

    println!(
        "[upload] task {} total_chunks={} status={}",
        task_id, task_total_chunks, task_status,
    );
    // TASK-029：断点续传——既有 UPLOADING 任务查询位图，已收块跳过
    let mut done_bitmap: Vec<u8> = Vec::new();
    let mut server_chunk: Option<usize> = None;
    // 常规路径：任务句柄与分块参数（秒传已在上面提前返回）
    if task_status == "UPLOADING" {
        if let Ok(state) = client.get_task(token, project_id, task_id) {
            if let (Some(b64), Some(received), Some(cb)) = (&state.chunk_bitmap_b64, state.received_chunks, state.chunk_bytes) {
                use base64::Engine as _;
                if let Ok(decoded) = base64::engine::general_purpose::STANDARD.decode(b64) {
                    done_bitmap = decoded;
                    server_chunk = Some(cb as usize);
                    println!("[upload] resume state: received {}/{} chunks", received, task_total_chunks);
                    // TASK-056：把服务端回显的位图回传给 UI（队列项「已收块可视化」的真实数据源）
                    if !b64.is_empty() {
                        bitmap(b64, received, task_total_chunks);
                    }
                }
            }
        }
    }
    if task_status != "UPLOADING" {
        // 非 UPLOADING（如秒传 instant 路径返回的任务态）——直接 complete 让服务端终裁
        let done = client
            .upload_complete(token, project_id, task_id)
            .map_err(to_api_error)?;
        progress(1.0);
            // TASK-049：上传完成 → 清除本地元数据（不留垃圾）
            crate::upload_resume::remove_meta(task_id);
        return Ok(done);
    }
    let bytes = std::fs::read(path).map_err(|e| ApiError {
        code: "local".into(),
        message: e.to_string(),
    })?;
    // 块边界以服务端为准：chunk_bytes 由 getTask 回显；缺失时才按 ceil 推导兜底
    let chunk = server_chunk.unwrap_or_else(|| ((task_size as usize) + (task_total_chunks as usize) - 1) / (task_total_chunks as usize));
    let total = task_total_chunks.max(1) as usize;
    for idx in 0..total {
        let already = done_bitmap.get(idx / 8).map(|b| (b >> (idx % 8)) & 1).unwrap_or(0) == 1;
        if already {
            progress((idx + 1) as f64 / total as f64);
            continue;
        }
        let start = idx * chunk;
        let end = ((idx + 1) * chunk).min(bytes.len());
        client
            .upload_chunk(token, project_id, task_id, idx as i64, bytes[start..end].to_vec())
            .map_err(to_api_error)?;
        progress((idx + 1) as f64 / total as f64);
    }
    let done = client
        .upload_complete(token, project_id, task_id)
        .map_err(to_api_error)?;
    progress(1.0);
            // TASK-049：上传完成 → 清除本地元数据（不留垃圾）
            crate::upload_resume::remove_meta(task_id);
    Ok(done)
}

/// 目录树流程：拍平为 (id, 缩进名) 行供上传向导下拉。
pub fn list_categories_flow(
    base_addr: &str,
    timeout_ms: u64,
    token: &str,
    project_id: i64,
) -> Result<Vec<(i64, String)>, ApiError> {
    let client = ApiClient::new(base_addr.to_string(), timeout_ms).map_err(to_api_error)?;
    client.list_categories(token, project_id).map_err(to_api_error)
}

/// 创建目录流程（上传向导自建）。
pub fn create_category_flow(
    base_addr: &str,
    timeout_ms: u64,
    token: &str,
    project_id: i64,
    name: &str,
) -> Result<i64, ApiError> {
    let client = ApiClient::new(base_addr.to_string(), timeout_ms).map_err(to_api_error)?;
    client.create_category(token, project_id, name).map_err(to_api_error)
}


/// 上传前校验（F3.1 G-D05）：0 字节拒绝；.zip 包空/无有效条目拒绝；路径穿越拒绝。
/// 返回 Err(原因文本)——调用方展示后终止上传。
///
/// <p>本封装不含大小上限（无参版本按无上限处理）；生产路径用
/// [`validate_upload_file_with_limits`]（端侧详设 §3.7 校验三连含大小上限）。
pub fn validate_upload_file(path: &std::path::Path) -> Result<(), String> {
    validate_upload_file_with_limits(path, None)
}

/// 上传前校验（含大小上限；`max_bytes = None` 表示不限）。
///
/// <p>TASK-046：大小上限为**拒绝档**，报错**含上限值**（端侧详设 §3.7：「大小上限（拒绝档，
/// 行内报错含上限值）」）——本地预检即拒，不等服务端往返。
pub fn validate_upload_file_with_limits(
    path: &std::path::Path,
    max_bytes: Option<u64>,
) -> Result<(), String> {
    let meta = std::fs::metadata(path).map_err(|e| format!("文件不可读: {}", e))?;
    if meta.len() == 0 {
        return Err("0 字节文件拒绝（秒传体系无空哈希歧义，G-D05）".to_string());
    }
    if let Some(limit) = max_bytes {
        if meta.len() > limit {
            return Err(format!(
                "文件大小 {} 字节超过上限 {} 字节（{:.2} GB）——请压缩后再传",
                meta.len(),
                limit,
                limit as f64 / 1024.0 / 1024.0 / 1024.0
            ));
        }
    }
    let name = path.file_name().map(|s| s.to_string_lossy().to_string()).unwrap_or_default();
    if name.to_ascii_lowercase().ends_with(".zip") {
        let f = std::fs::File::open(path).map_err(|e| format!("zip 打开失败: {}", e))?;
        let mut archive = zip::ZipArchive::new(f).map_err(|e| format!("zip 包损坏: {}", e))?;
        if archive.is_empty() {
            return Err("空 zip 拒绝（无任何条目，G-D05）".to_string());
        }
        let mut valid = 0usize;
        for i in 0..archive.len() {
            let entry = archive.by_index(i).map_err(|e| format!("zip 条目不可读: {}", e))?;
            if entry.is_dir() {
                continue;
            }
            let raw = entry.name().to_string();
            if raw.contains("..") || raw.starts_with('/') || raw.contains(':') {
                return Err(format!("zip 路径穿越拒绝（G-D05 安全）: {}", raw));
            }
            valid += 1;
        }
        if valid == 0 {
            return Err("zip 无有效文件条目拒绝（仅空目录，G-D05）".to_string());
        }
    }
    Ok(())
}

#[cfg(test)]
mod validate_limit_tests {
    use super::*;

    #[test]
    fn validate_rejects_over_limit_with_value() {
        // 反例：超过上限 → 拒绝，且报错含上限值（端侧详设 §3.7「行内报错含上限值」）
        let p = std::env::temp_dir().join(format!("limit-{}.bin", std::process::id()));
        std::fs::write(&p, b"0123456789").unwrap();
        let err = validate_upload_file_with_limits(&p, Some(5))
            .expect_err("超限应被拒绝");
        assert!(err.contains("超过上限"), "报错应说明超限: {}", err);
        assert!(err.contains("5"), "报错应含上限值: {}", err);
        let _ = std::fs::remove_file(&p);
    }

    #[test]
    fn validate_allows_within_limit() {
        // 正例：未超限 → 通过（限制生效但不误拒）
        let p = std::env::temp_dir().join(format!("limit-ok-{}.bin", std::process::id()));
        std::fs::write(&p, b"0123456789").unwrap();
        assert!(validate_upload_file_with_limits(&p, Some(1024)).is_ok());
        assert!(validate_upload_file_with_limits(&p, None).is_ok(), "None 表示不限");
        let _ = std::fs::remove_file(&p);
    }

    #[test]
    fn validate_still_rejects_zero_byte() {
        // 反例：0 字节仍拒（大小上限不得绕过 G-D05 的 0 字节拒绝）
        let p = std::env::temp_dir().join(format!("limit-zero-{}.bin", std::process::id()));
        std::fs::write(&p, b"").unwrap();
        let err = validate_upload_file_with_limits(&p, Some(1024))
            .expect_err("0 字节应被拒绝");
        assert!(err.contains("0 字节"), "报错应说明 0 字节: {}", err);
        let _ = std::fs::remove_file(&p);
    }
}

#[cfg(test)]
mod validate_tests {
    use super::*;

    #[test]
    fn empty_file_rejected() {
        let dir = std::env::temp_dir();
        let p = dir.join("mist-t-empty.bin");
        std::fs::write(&p, b"").unwrap();
        let err = validate_upload_file(&p).unwrap_err();
        assert!(err.contains("0 字节"), "err={}", err);
        let _ = std::fs::remove_file(&p);
    }

    #[test]
    fn empty_zip_rejected() {
        let dir = std::env::temp_dir();
        let p = dir.join("mist-t-empty.zip");
        let f = std::fs::File::create(&p).unwrap();
        let zw = zip::ZipWriter::new(f);
        let _ = zw.finish().unwrap();
        let err = validate_upload_file(&p).unwrap_err();
        assert!(err.contains("空 zip"), "err={}", err);
        let _ = std::fs::remove_file(&p);
    }

    #[test]
    fn traversal_zip_rejected() {
        let dir = std::env::temp_dir();
        let p = dir.join("mist-t-trav.zip");
        let f = std::fs::File::create(&p).unwrap();
        let mut zw = zip::ZipWriter::new(f);
        let opts: zip::write::SimpleFileOptions = Default::default();
        zw.start_file("../evil.txt", opts).unwrap();
        std::io::Write::write_all(&mut zw, b"evil").unwrap();
        let _ = zw.finish().unwrap();
        let err = validate_upload_file(&p).unwrap_err();
        assert!(err.contains("路径穿越"), "err={}", err);
        let _ = std::fs::remove_file(&p);
    }

    #[test]
    fn valid_zip_passes() {
        let dir = std::env::temp_dir();
        let p = dir.join("mist-t-valid.zip");
        let f = std::fs::File::create(&p).unwrap();
        let mut zw = zip::ZipWriter::new(f);
        let opts: zip::write::SimpleFileOptions = Default::default();
        zw.start_file("ok.txt", opts).unwrap();
        std::io::Write::write_all(&mut zw, b"fine").unwrap();
        let _ = zw.finish().unwrap();
        assert!(validate_upload_file(&p).is_ok());
        let _ = std::fs::remove_file(&p);
    }
}

/// 登出流程（20 §4.2；Token 作废，服务端写 LOGOUT 审计）。
pub fn logout(base_addr: &str, timeout_ms: u64, token: &str) -> Result<(), ApiError> {
    let client = ApiClient::new(base_addr.to_string(), timeout_ms).map_err(|e| ApiError {
        code: "transport".to_string(),
        message: e.to_string(),
    })?;
    client.logout(token).map_err(to_api_error)
}

/// 改密流程（20 §4.3；旧口令校验通过后更新，并失效该用户其他会话）。
pub fn change_password(
    base_addr: &str,
    timeout_ms: u64,
    token: &str,
    old_password: &str,
    new_password: &str,
) -> Result<(), ApiError> {
    let client = ApiClient::new(base_addr.to_string(), timeout_ms).map_err(|e| ApiError {
        code: "transport".to_string(),
        message: e.to_string(),
    })?;
    client
        .change_password(token, old_password, new_password)
        .map_err(to_api_error)
}