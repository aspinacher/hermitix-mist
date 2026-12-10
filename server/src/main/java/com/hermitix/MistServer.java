package com.hermitix;

import com.hermitix.config.ConfigLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

/**
 * 服务端主入口（M0 骨架，TASK-001）。
 *
 * 生命周期（01 §11.3 类职责）：读配置 → 装配 → 启动 → 优雅停机。
 * M0 本步只落地「读配置 + 进程骨架 + 停机钩子占位」；Netty 装配（TASK-004）与
 * 业务端点（TASK-005/006）随后挂接。
 */
public final class MistServer {

    private static final Logger LOG = LoggerFactory.getLogger(MistServer.class);

    private MistServer() {
    }

    public static void main(String[] args) {
        Path configPath = resolveConfigPath(args);
        ConfigLoader config;
        try {
            config = ConfigLoader.load(configPath);
        } catch (ConfigLoader.ConfigException e) {
            // 缺必填配置启动显式失败（M6 F6.4 + 反硬编码规则）：错误信息指明键名，退出码 2 与运行期异常区分
            LOG.error("启动失败：{}", e.getMessage());
            System.exit(2);
            return;
        }
        // TASK-002/010：Flyway 迁移（V1 schema + V2 种子）——schema 未就绪则启动失败（fail-fast 口径）
        int migrated = com.hermitix.domain.FlywayMigrator.migrate(config);
        LOG.info("hermitix-mist 服务端装配启动（M0 TASK-001/004）：host={} port={} mDNS 服务名={} 本次迁移 {} 个脚本",
                config.getString("server.host"),
                config.getString("server.port"),
                ConfigLoader.MDNS_SERVICE_TYPE,
                migrated);

        // TASK-004/005：注册表式路由（R7 契约表）。M0 首批端点 = auth 族（20 §四 4.1~4.3 字段级）；
        // ping/version/health 随 TASK-006 挂接；未注册路径统一 404（11 场景 32 注册表语义）。
        com.hermitix.net.HttpRouter router = new com.hermitix.net.HttpRouter();
        com.hermitix.net.AuthFilter authFilter = wireAuth(router, configPath);
        final com.hermitix.net.NettyBootstrap netty = new com.hermitix.net.NettyBootstrap(
                config.getString("server.host"), config.getInt("server.port"), router, authFilter);
        netty.start();
        LOG.info("后续挂接点：认证端点（TASK-005）/ 保活版本健康（TASK-006）/ mDNS 注册（TASK-008）");

        LOG.info("端点契约表已注册（6 条：auth×3 + ping/version/health）");

        // TASK-008：mDNS 注册（_hermitix._tcp.local.；端口与 TXT 外置）；失败降级不阻断启动
        com.hermitix.net.MdnsRegistrar mdns = new com.hermitix.net.MdnsRegistrar(config);
        boolean mdnsUp = mdns.register();
        if (!mdnsUp) {
            LOG.warn("mDNS 未注册——自动发现不可用，已保存地址直连不受影响（01 §6.3 降级路径）");
        }
        final Thread mainThread = Thread.currentThread();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            LOG.info("优雅停机：注销 mDNS → 关闭 Netty 接入");
            mdns.unregister();
            netty.stop();
            mainThread.interrupt();
        }, "mist-shutdown"));
        try {
            Thread.currentThread().join();
        } catch (InterruptedException e) {
            // 收到停机信号：钩子已执行 netty.stop()，主线程退出即进程终止
        }
    }

    /**
     * 装配 auth 端点（TASK-005）：TxTemplate + PasswordHasher + AuthService + 契约表注册。
     * 装配失败（典型：MySQL 不可达）不阻断进程启动，端点表现为 404 并显式告警。
     */
    private static com.hermitix.net.AuthFilter wireAuth(com.hermitix.net.HttpRouter router, Path configPath) {
        try {
            // 端点族装配（auth/ping/version/health；失败仍 fail-soft=端点 404，保持 M0 韧性）
            wireAuthLegacy(router, configPath);
            // TASK-014：鉴权上下文解析器（session.token → user 身份；与端点同源 SqlSession）
            ConfigLoader cfg = ConfigLoader.load(configPath);
            com.hermitix.domain.TxTemplate tx = new com.hermitix.domain.TxTemplate(
                    com.hermitix.domain.DomainDataSource.build(cfg));
            com.hermitix.net.AuthContext.SessionUserResolver resolver = token -> tx.inTx(session -> {
                com.hermitix.domain.mapper.SessionMapper sessions =
                        session.getMapper(com.hermitix.domain.mapper.SessionMapper.class);
                com.hermitix.domain.model.Session ses = sessions.selectByToken(token);
                if (ses == null || ses.getExpireAt() == null
                        || ses.getExpireAt().isBefore(java.time.LocalDateTime.now())) {
                    return null;
                }
                com.hermitix.domain.model.User user = session.getMapper(
                        com.hermitix.domain.mapper.UserMapper.class).selectById(ses.getUserId());
                if (user == null || !"ACTIVE".equals(user.getStatus())) {
                    return null;
                }
                return new com.hermitix.net.AuthContext.SessionIdentity(
                        user.getId(), user.getUsername(), user.getDisplayName(), user.getGlobalRole());
            });
            com.hermitix.net.AuthFilter filter = new com.hermitix.net.AuthFilter(router, resolver);
            LOG.info("鉴权过滤器已装配（TASK-014）：Bearer 会话通道 + api_key 只读通道 + project_id 隔离强制");
            return filter;
        } catch (RuntimeException ex) {
            // TASK-014：鉴权过滤器装配失败=启动失败（鉴权不可静默降级；MySQL 已在 Flyway 阶段证明可达）
            throw new IllegalStateException("鉴权过滤器装配失败（拒绝无鉴权启动）: " + ex.getMessage(), ex);
        }
    }

    private static void wireAuthLegacy(com.hermitix.net.HttpRouter router, Path configPath) {
        try {
            // 与 main 同一配置源（--config 解析结果），杜绝双源/config 漂移
            ConfigLoader cfg = ConfigLoader.load(configPath);
            org.apache.ibatis.session.SqlSessionFactory factory = com.hermitix.domain.DomainDataSource.build(cfg);
            com.hermitix.domain.TxTemplate tx = new com.hermitix.domain.TxTemplate(factory);
            int bcryptRounds = cfg.getInt("auth.bcrypt-rounds");
            com.hermitix.security.PasswordHasher hasher = new com.hermitix.security.PasswordHasher(bcryptRounds);
            // TASK-032：审计轨真落地——真实写 audit_log（此前为 LOG.debug 占位，表从未被写入）
            com.hermitix.api.AuthService.AuditRecorder auditRecorder = new com.hermitix.api.AuditTrailWriter();
            com.hermitix.api.AuthService auth = new com.hermitix.api.AuthService(cfg, tx, hasher,
                    () -> auditRecorder);
            com.hermitix.api.AuthHandler.register(router, auth);
            // TASK-006：保活/版本/健康三端点（契约表与 auth 族同表集中登记=R7）
            com.hermitix.api.PingService ping = new com.hermitix.api.PingService(cfg, tx);
            com.hermitix.api.VersionService version = new com.hermitix.api.VersionService(tx);
            // TASK-007：storage 探针换绑真实 RustFsClient（probe：连通=up+实测延迟）
            com.hermitix.storage.RustFsClient rustfs = new com.hermitix.storage.RustFsClient(cfg);
            com.hermitix.api.HealthService health = new com.hermitix.api.HealthService(tx, rustfs::probe);
            boolean reachable = rustfs.bucketExists();
            if (!reachable) {
                // TASK-018：部署自愈——bucket 不存在则创建（RustFS 新部署无桶即上传全链路不可用）
                rustfs.ensureBucket();
                LOG.info("RustFS bucket 已自愈创建: {}（endpoint={}）", rustfs.bucket(), rustfs.endpoint());
            }
            com.hermitix.api.OpsHandler.register(router, ping, version, health);
            // TASK-015：M2 项目端点族（projects/members 八端点，authRequired+requiresProject）
            // TASK-032：复用上方 auditRecorder（审计轨真落地——真实写 audit_log）
            java.util.function.Supplier<com.hermitix.api.AuthService.AuditRecorder> audit =
                    () -> auditRecorder;
            com.hermitix.api.ProjectAuthz authz = new com.hermitix.api.ProjectAuthz(tx);
            com.hermitix.api.ProjectService projectService = new com.hermitix.api.ProjectService(
                    tx, 20, audit, authz);
            com.hermitix.api.ProjectHandler.register(router, projectService);
            // TASK-016：M3 目录/标签端点族（七端点，requiresProject）
            com.hermitix.api.CategoryTagService categoryTagService = new com.hermitix.api.CategoryTagService(
                    tx, authz, audit);
            com.hermitix.api.CategoryTagHandler.register(router, categoryTagService);
            // TASK-017：M3 素材端点族（五端点，requiresProject）
            com.hermitix.api.AssetService assetService = new com.hermitix.api.AssetService(
                    tx, authz, audit);
            com.hermitix.api.AssetHandler.register(router, assetService);
            // TASK-018：M3 上传链路（四端点，requiresProject；RustFsClient 即 BlobStore）
            com.hermitix.api.UploadService uploadService = new com.hermitix.api.UploadService(
                    tx, authz, rustfs, cfg, audit);
            com.hermitix.api.UploadHandler.register(router, uploadService);
            // TASK-019：M4 版本/锁定端点族（四端点，requiresProject）
            com.hermitix.api.VersionLockService versionLockService = new com.hermitix.api.VersionLockService(
                    tx, authz, cfg, audit);
            com.hermitix.api.VersionLockHandler.register(router, versionLockService);
            // TASK-020：M3 审核端点族（三端点；pending 无项目头，角色范围）
            com.hermitix.api.ReviewService reviewService = new com.hermitix.api.ReviewService(
                    tx, authz, audit);
            com.hermitix.api.ReviewHandler.register(router, reviewService);
            // TASK-021：M3 下载端点族（三端点；全族 api_key 只读放行）
            com.hermitix.api.DownloadService downloadService = new com.hermitix.api.DownloadService(
                    tx, authz, rustfs, cfg, audit);
            com.hermitix.api.DownloadHandler.register(router, downloadService);
            // TASK-022：M5 处理端点族（meta/spec-reports/thumbnail；api_key 只读）
            com.hermitix.api.ProcessService processService = new com.hermitix.api.ProcessService(
                    tx, rustfs);
            com.hermitix.api.ProcessHandler.register(router, processService, authz);
            // TASK-023：M6 管理端点族（recycle 彻底删除/users/configs）
            com.hermitix.api.AdminService adminService = new com.hermitix.api.AdminService(
                    tx, authz, rustfs, audit);
            // TASK-039：导出后台执行队列（异步化——创建即返回，进度可见）
            com.hermitix.export.ExportQueue exportQueue = new com.hermitix.export.ExportQueue();
            exportQueue.start();
            // TASK-034：M6 F6.3 资产导出服务（模板托管 + 三视图 + 任务化）
            com.hermitix.api.AssetExportService exportService = new com.hermitix.api.AssetExportService(
                    tx, authz, cfg, exportQueue, audit);
            // TASK-043：F6.5 导出任务超期清理（保留期/调度外置；停机随容器退出）
            com.hermitix.export.ExportCleanupTask exportCleanup =
                    new com.hermitix.export.ExportCleanupTask(tx, cfg);
            exportCleanup.start();
            com.hermitix.api.AdminHandler.register(router, adminService, exportService, exportCleanup);
            // 停机时优雅关闭导出队列（等待在途任务完成，超时放弃等待）
            Runtime.getRuntime().addShutdownHook(new Thread(() -> exportQueue.shutdown(5000),
                    "export-queue-shutdown"));
            Runtime.getRuntime().addShutdownHook(new Thread(exportCleanup::shutdown,
                    "export-cleanup-shutdown"));

            // TASK-024：游戏接入（games/api-keys 生命周期；系统管理员）
            com.hermitix.api.GameService gameService = new com.hermitix.api.GameService(tx, audit);
            com.hermitix.api.GameHandler.register(router, gameService);
        } catch (Exception e) {
            LOG.error("auth 端点装配失败（数据库不可用？端点将表现为 404）: {}", e.toString());
        }
    }
    private static Path resolveConfigPath(String[] args) {
        for (int i = 0; i < args.length - 1; i++) {
            if ("--config".equals(args[i])) {
                return Path.of(args[i + 1]);
            }
        }
        return Path.of("config/application.yml");
    }

}