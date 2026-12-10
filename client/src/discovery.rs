
//! mDNS 服务发现客户端（TASK-011/012 连接状态机首位来源）。
//!
//! mdns-sd 浏览 `_hermitix._tcp.local.`（01 §6.3）；多网卡/多实例以首个响应为准
//! （§6.3 要点：多网卡以「首个通过 ping 校验实例」兜底——校验在连接状态机层）。

use crate::config::SERVICE_TYPE;
use anyhow::{Context, Result};
use mdns_sd::{ResolvedService, ServiceDaemon, ServiceEvent};
use std::time::Duration;

/// 发现结果（host:port——地址供 ApiClient 直连）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DiscoveredServer {
    pub host: String,
    pub port: u16,
    pub instance: String,
}

/// 浏览服务（阻塞至超时；超时无实例返回 Ok(None)）。
/// full_name 过滤由 mdns-sd 按服务类型完成；TXT instance 优先取服务名。
pub fn discover(timeout: Duration) -> Result<Option<DiscoveredServer>> {
    let daemon = ServiceDaemon::new().context("mDNS 守护启动失败（无可用网络接口？）")?;
    let receiver = daemon.browse(SERVICE_TYPE).context("mDNS 浏览启动失败")?;
    let deadline = std::time::Instant::now() + timeout;
    loop {
        let remaining = deadline.saturating_duration_since(std::time::Instant::now());
        if remaining.is_zero() {
            daemon.stop_browse(SERVICE_TYPE).ok();
            shutdown(daemon);
            return Ok(None);
        }
        match receiver.recv_timeout(remaining) {
            Ok(ServiceEvent::ServiceResolved(info)) => {
                let server = to_server(info.as_ref());
                daemon.stop_browse(SERVICE_TYPE).ok();
                shutdown(daemon);
                return Ok(Some(server));
            }
            Ok(_) => continue,
            Err(_) => {
                daemon.stop_browse(SERVICE_TYPE).ok();
                shutdown(daemon);
                return Ok(None);
            }
        }
    }
}

fn to_server(info: &ResolvedService) -> DiscoveredServer {
    let host = info
        .get_addresses()
        .iter()
        .next()
        .map(|a| a.to_string())
        .unwrap_or_else(|| info.get_hostname().to_string());
    DiscoveredServer {
        host,
        port: info.get_port(),
        instance: info.get_fullname().to_string(),
    }
}

fn shutdown(daemon: ServiceDaemon) {
    // mdns-sd 的 ServiceDaemon 内部为 JoinHandle 持有；drop 即停线程（0.22 语义）
    drop(daemon);
}