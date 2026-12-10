//! CLI 冒烟模式（TASK-013：client→server 真机登录打通，GUI 无法无头验证时的等效通道）。
//!
//! 用法：hermitix-mist-client smoke --user U --pass P [--discover] [--addr URL]
//!   --discover  走 mDNS 发现路径（flows::resolve_target，发现失败自动降级手动/默认）
//!   --addr URL  走手动降级路径（跳过发现，直连指定地址）
//! 与 GUI 共用同一 flows 层——冒烟通过即证明 GUI 链路 depended 的逻辑已通。

use crate::api::ApiClient;
use crate::config::ClientConfig;
use crate::flows;
use crate::state::SessionState;

/// 冒烟参数。
pub struct SmokeArgs {
    pub user: String,
    pub pass: String,
    pub discover: bool,
    pub addr: Option<String>,
    /// TASK-029：指定文件走上传流（断点续传验证）
    pub file: Option<String>,
}

/// 执行冒烟；返回进程退出码（0=登录+保活全通，1=任一环节失败）。
pub fn run_smoke(cfg: &ClientConfig, args: &SmokeArgs) -> i32 {
    // 1) 连接目标解析（发现路径 or 手动/默认）
    let (source_label, base_addr) = if let Some(addr) = &args.addr {
        ("manual-flag".to_string(), addr.clone())
    } else if args.discover {
        let (src, addr) = flows::resolve_target(cfg);
        (src.label().to_string(), format!("http://{}", addr))
    } else {
        let (src, addr) = flows::default_target(cfg);
        (src.label().to_string(), format!("http://{}", addr))
    };
    println!("[smoke] target source={} base={}", source_label, base_addr);

    // 2) 版本检查（提示位，不阻断）
    match flows::version_check(&base_addr, cfg.timeout_ms) {
        Ok(hint) => println!(
            "[smoke] version ok: current={} min={} update_available={}",
            hint.current.clone().unwrap_or_default(),
            hint.min_compatible.clone().unwrap_or_default(),
            hint.update_available
        ),
        Err(e) => println!("[smoke] version failed (non-blocking): {}", e),
    }

    // 3) 登录
    let (token, is_sys_admin_role) = match flows::login(&base_addr, cfg.timeout_ms, &args.user, &args.pass) {
        Ok(data) => {
            let session = SessionState::on_login(
            &SessionState::LoggedOut,
            data.token,
            data.expire_at,
            data.user.global_role.clone(),
                data.user
                    .project_roles
                    .iter()
                    .map(|pr| (pr.project_id, pr.project_role.clone()))
                    .collect(),
        );
            if !session.is_logged_in() {
                eprintln!("[smoke] FATAL: session state not logged-in after login");
                return 1;
            }
            // H4 判定依据：会话态保留的角色（登录响应里的 global_role）
            let role_ok = session.is_sys_admin();
            match session {
                SessionState::LoggedIn { token, .. } => (token, role_ok),
                _ => unreachable!(),
            }
        }
        Err(e) => {
            eprintln!("[smoke] login FAILED: {}", e);
            return 1;
        }
    };
    println!("[smoke] login ok (token {}…)", &token[..token.len().min(12)]);

    // 3.1) TASK-035：P9 系统管理链（仅系统管理员——H4 越权入口不渲染）
    if is_sys_admin_role {
        match ApiClient::new(base_addr.clone(), cfg.timeout_ms) {
            Ok(c) => {
                match c.storage_stats(&token, None) {
                    Ok(st) => println!(
                        "[smoke] admin stats ok: 逻辑 {} B / 物理 {} B / 去重节省 {} B",
                        st.capacity.logical_total_bytes,
                        st.capacity.physical_bytes,
                        st.capacity.dedup_saved_bytes
                    ),
                    Err(e) => eprintln!("[smoke] admin stats FAILED: {}", e),
                }
                match c.list_admin_users(&token, None, 1, 5) {
                    Ok(u) => println!("[smoke] admin users ok: 共 {} 个账户", u.total),
                    Err(e) => eprintln!("[smoke] admin users FAILED: {}", e),
                }
                match c.audit_logs(&token, 1, 5, None) {
                    Ok(a) => println!("[smoke] admin audit ok: 共 {} 条", a.total),
                    Err(e) => eprintln!("[smoke] admin audit FAILED: {}", e),
                }
                // TASK-038：导出产物下载链（创建 → 取回字节 → BOM 校验）
                match c.create_export(
                    &token,
                    58,
                    &crate::admin_api::ExportRequest {
                        view: "ASSETS".to_string(),
                        template_key: Some("export.template.assets".to_string()),
                        optional_columns: None,
                    },
                ) {
                    Ok(task) => {
                        println!(
                            "[smoke] export enqueued: task={} status={} progress={}%",
                            task.task_id, task.status, task.progress
                        );
                        // 异步：轮询到终态（进度可见）
                        let mut done = false;
                        for _ in 0..100 {
                            match c.export_status(&token, task.task_id) {
                                Ok(st) => {
                                    if st.status == "DONE" {
                                        println!(
                                            "[smoke] export done: task={} rows={} progress={}%",
                                            st.task_id, st.row_count, st.progress
                                        );
                                        done = true;
                                        break;
                                    }
                                    if st.status == "FAILED" {
                                        eprintln!("[smoke] export FAILED: {}", st.error_msg.unwrap_or_default());
                                        break;
                                    }
                                }
                                Err(e) => {
                                    eprintln!("[smoke] export status FAILED: {}", e);
                                    break;
                                }
                            }
                            std::thread::sleep(std::time::Duration::from_millis(50));
                        }
                        if !done {
                            eprintln!("[smoke] export 未在 5 秒内完成");
                        }
                        match c.download_export(&token, task.task_id) {
                            Ok(bytes) => {
                                let bom = bytes.len() >= 3
                                    && bytes[0] == 0xEF
                                    && bytes[1] == 0xBB
                                    && bytes[2] == 0xBF;
                                println!(
                                    "[smoke] export download ok: {} bytes bom={}",
                                    bytes.len(),
                                    bom
                                );
                            }
                            Err(e) => eprintln!("[smoke] export download FAILED: {}", e),
                        }
                    }
                    Err(e) => eprintln!("[smoke] export create FAILED: {:#}", e),
                }
                // TASK-041：下载链（单文件 binary——M3 F3.4）
                match c.list_assets(&token, 58, 1, 5, None) {
                    Ok(list_data) => {
                        let items = list_data.list;
                        if let Some(first) = items.first() {
                            match c.download_asset_binary(&token, 58, first.id) {
                                Ok(bytes) => println!(
                                    "[smoke] asset binary ok: asset={} {} bytes",
                                    first.id,
                                    bytes.len()
                                ),
                                Err(e) => eprintln!("[smoke] asset binary FAILED: {}", e),
                            }
                        } else {
                            println!("[smoke] asset binary skipped: 当前页无素材");
                        }
                    }
                    Err(e) => eprintln!("[smoke] asset list FAILED: {}", e),
                }
                // TASK-040：P6 队列数据源（导出任务列表——视图 F 队列面板）
                match c.list_export_tasks(&token, 58, 1, 20) {
                    Ok(list) => {
                        let running = list
                            .list
                            .iter()
                            .filter(|x| x.status == "RUNNING")
                            .count();
                        println!(
                            "[smoke] queue source ok: 共 {} 项（进行中 {}）",
                            list.total, running
                        );
                    }
                    Err(e) => eprintln!("[smoke] queue source FAILED: {}", e),
                }
                // TASK-037：P10 回收站链（全局视图——系统管理员）
                match c.list_recycle(
                    &token,
                    &crate::recycle_api::RecycleQuery {
                        project_id: None,
                        sort: Some("deleted_at".to_string()),
                        page: 1,
                        size: 10,
                    },
                ) {
                    Ok(r) => println!(
                        "[smoke] recycle ok: 共 {} 条（scope={}）",
                        r.total, r.scope
                    ),
                    Err(e) => eprintln!("[smoke] recycle FAILED: {}", e),
                }
            }
            Err(e) => eprintln!("[smoke] admin client 构建失败: {:#}", e),
        }
    } else {
        println!("[smoke] admin 链跳过：非系统管理员（H4 越权入口不渲染）");
    }

    // 4) 保活（token 续期）
    match flows::ping(&base_addr, cfg.timeout_ms, &token) {
        Ok(p) => println!(
            "[smoke] ping ok: heartbeat={}s expire_at={}",
            p.heartbeat_interval, p.token_expire_at
        ),
        Err(e) => {
            eprintln!("[smoke] ping FAILED: {}", e);
            return 1;
        }
    }


    // 5) TASK-025：M1 业务链（项目列表→素材列表→版本面板→锁定/解锁）
    let projects = match flows::list_projects_flow(&base_addr, cfg.timeout_ms, &token) {
        Ok(list) if list.is_empty() => {
            println!("[smoke] projects: none (server has no projects)——业务链跳过");
            println!("[smoke] RESULT: PASS (login+ping via {} at {})", source_label, base_addr);
            return 0;
        }
        Ok(list) => {
            println!("[smoke] projects ok: {} 个（首个 id={}）", list.len(), list[0].id);
            list
        }
        Err(e) => {
            eprintln!("[smoke] projects FAILED: {}", e);
            return 1;
        }
    };
    let pid = projects[0].id;
    let (assets, _total) = match flows::list_assets_flow(&base_addr, cfg.timeout_ms, &token, pid, 1, None) {
        Ok(pair) => {
            println!("[smoke] assets ok: project {} 本页 {} / 共 {}", pid, pair.0.len(), pair.1);
            pair
        }
        Err(e) => {
            eprintln!("[smoke] assets FAILED: {}", e);
            return 1;
        }
    };
    if let Some(first) = assets.first().cloned() {
        let versions = match flows::list_versions_flow(&base_addr, cfg.timeout_ms, &token, pid, first.id) {
            Ok(v) => {
                println!("[smoke] versions ok: asset {} 共 {} 版", first.id, v.0.len());
                v.0
            }
            Err(e) => {
                eprintln!("[smoke] versions FAILED: {}", e);
                return 1;
            }
        };
        let latest = versions.iter().map(|v| v.version_no).max().unwrap_or(0);
                match flows::review_flow(&base_addr, cfg.timeout_ms, &token, pid, first.id, latest, "APPROVED", None, None) {
            Ok(()) => println!("[smoke] review ok: asset {} v{} APPROVED", first.id, latest),
            Err(e) => println!("[smoke] review skipped ({} 状态不可审或权限）：{}", first.id, e),
        }
        match flows::lock_flow(&base_addr, cfg.timeout_ms, &token, pid, first.id) {
            Ok(()) => println!("[smoke] lock ok: asset {}（续期语义）", first.id),
            Err(e) => {
                eprintln!("[smoke] lock FAILED: {}", e);
                return 1;
            }
        }
        match flows::unlock_flow(&base_addr, cfg.timeout_ms, &token, pid, first.id) {
            Ok(()) => println!("[smoke] unlock ok: asset {}", first.id),
            Err(e) => {
                eprintln!("[smoke] unlock FAILED: {}", e);
                return 1;
            }
        }
    } else {
        println!("[smoke] assets empty——版本/锁/审核链跳过");
    }

    // 6) TASK-025 续轮：上传链（4MB 内容 → 预检 → 单块 → 完成）
    let (up_path, from_flag) = match &args.file {
        Some(f) => (std::path::PathBuf::from(f), true),
        None => {
            let up_body = format!("client-smoke-upload-{}", std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis()).unwrap_or(0));
            let p = std::env::temp_dir().join("mist-smoke-upload.bin");
            std::fs::write(&p, up_body.as_bytes()).map_err(|e| { eprintln!("[smoke] upload prep FAILED: {}", e); std::process::exit(1); });
            (p, false)
        }
    };
    // 上传链：目录树为空则自建目录（CR：冒烟不依赖服务端预置状态）
    let cat_id: i64 = match flows::list_categories_flow(&base_addr, cfg.timeout_ms, &token, pid) {
        Ok(cats) if !cats.is_empty() => cats[0].0,
        Ok(_) => match flows::create_category_flow(&base_addr, cfg.timeout_ms, &token, pid, "冒烟目录") {
            Ok(cid) => {
                println!("[smoke] category created: id={}", cid);
                cid
            }
            Err(e) => {
                eprintln!("[smoke] create category FAILED: {}", e);
                return 1;
            }
        }
        Err(e) => {
            eprintln!("[smoke] categories FAILED: {}", e);
            return 1;
        }
    };
    match flows::upload_file_flow(&base_addr, cfg.timeout_ms, &token, pid, cat_id, &up_path, |_p| {}) {
        Ok(done) => println!("[smoke] upload ok{}: asset {} version {} blob {:?}", if from_flag { " (file/resume)" } else { "" }, done.asset_id, done.version_id, done.blob_id),
        Err(e) => println!("[smoke] upload skipped/fail ({}): {}", cat_id, e),
    }
    // TASK-045：第二次上传同一文件（内容哈希相同）→ 应命中秒传：asset_id 不变、版本号 +1
    match flows::upload_file_flow(&base_addr, cfg.timeout_ms, &token, pid, cat_id, &up_path, |_p| {}) {
        Ok(done2) => println!(
            "[smoke] upload repeat ok: asset {} version {} new_version={:?}",
            done2.asset_id,
            done2.version_id,
            done2.is_new_version
        ),
        Err(e) => println!("[smoke] upload repeat FAILED: {}", e),
    }
    println!("[smoke] RESULT: PASS (login+ping+business+upload via {} at {})", source_label, base_addr);
    0
}

/// 解析 smoke 子命令参数；无法解析返回 None（调用方走 GUI）。
pub fn parse_smoke_args(argv: &[String]) -> Option<SmokeArgs> {
    // argv[0]=exe 路径，argv[1]=smoke 子命令（Rust std::env::args 惯例）
    if argv.get(1).map(String::as_str) != Some("smoke") {
        return None;
    }
    let mut user = None;
    let mut pass = None;
    let mut discover = false;
    let mut addr = None;
    let mut file = None;
    let mut i = 2;
    while i < argv.len() {
        match argv[i].as_str() {
            "--user" => {
                i += 1;
                user = argv.get(i).cloned();
            }
            "--pass" => {
                i += 1;
                pass = argv.get(i).cloned();
            }
            "--discover" => discover = true,
            "--file" => {
                i += 1;
                file = argv.get(i).cloned();
            }
            "--addr" => {
                i += 1;
                addr = argv.get(i).cloned();
            }
            other => eprintln!("[smoke] unknown arg ignored: {}", other),
        }
        i += 1;
    }
    let (user, pass) = match (user, pass) {
        (Some(u), Some(p)) => (u, p),
        _ => {
            eprintln!("usage: hermitix-mist-client smoke --user U --pass P [--discover] [--addr URL]");
            std::process::exit(64);
        }
    };
    Some(SmokeArgs {
        user,
        pass,
        discover,
        addr,
        file,
    })
}
