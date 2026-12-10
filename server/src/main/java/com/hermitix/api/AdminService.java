package com.hermitix.api;

import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.AssetMapper;
import com.hermitix.domain.mapper.AuditLogMapper;
import com.hermitix.domain.mapper.StorageStatsMapper;
import com.hermitix.domain.mapper.AssetVersionMapper;
import com.hermitix.domain.mapper.FileBlobMapper;
import com.hermitix.domain.mapper.SystemConfigMapper;
import com.hermitix.domain.mapper.UserMapper;
import com.hermitix.domain.model.Asset;
import com.hermitix.domain.model.AuditLog;
import com.hermitix.domain.model.AssetVersion;
import com.hermitix.domain.model.FileBlob;
import com.hermitix.domain.model.ProjectMember;
import com.hermitix.domain.model.SystemConfig;
import com.hermitix.domain.model.User;
import com.hermitix.net.AuthContext;
import com.hermitix.storage.BlobStore;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 管理领域服务（TASK-023，M6 F6.1/F6.2/F6.4；20 §5.1 管理端点族）。
 *
 * <p>recycle 彻底删除：系统管理员全局 / 项目管理员项目内（3006 无权）；二次确认参数
 * （confirm=true 缺失即 2001）；**FileBlob ref_count 归零才清理对象**（DEC 版本引用逐一
 * 递减，全部版本删净后 blob 归零才物理删对象）；M3 状态机终态（仅 DELETED 可彻底删，
 * 非 3005）。
 * <p>admin users：创建/列表（分页+状态筛）/编辑禁用/重置密码（全族系统管理员，1006）。
 * <p>admin configs：查询/更新（写审计 CFG_UPDATE）。
 * <p>错误码：1006 无权 / 2001 参数 / 3005 回收站 / 4002 素材 / 4005 用户 / 5002 存储。
 */
public final class AdminService {

    private static final Logger LOG = LoggerFactory.getLogger(AdminService.class);

    public static final String ERR_FORBIDDEN = "1006";
    public static final String ERR_BAD_REQUEST = "2001";
    public static final String ERR_RECYCLED = "3005";
    public static final String ERR_ASSET_NOT_FOUND = "4002";
    public static final String ERR_USER_NOT_FOUND = "4005";
    public static final String ERR_STORAGE = "5002";

    public static final class AdminException extends RuntimeException {
        private final String code;

        public AdminException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private final TxTemplate tx;
    private final com.hermitix.api.ProjectAuthz authz;
    private final BlobStore store;
    private final Supplier<AuthService.AuditRecorder> auditRecorder;

    public AdminService(TxTemplate tx, com.hermitix.api.ProjectAuthz authz, BlobStore store,
                        Supplier<AuthService.AuditRecorder> auditRecorder) {
        this.tx = tx;
        this.authz = authz;
        this.store = store;
        this.auditRecorder = auditRecorder;
    }

    // ---------------- recycle 列表 ----------------

    /**
     * 回收站列表（M6 F6.1；20 §5.1 GET /api/v1/admin/recycle）。
     *
     * <p>视图口径（端侧详设 §3.10 + 原型视图 I）：
     * <ul>
     *   <li><b>全局视图</b>：系统管理员，projectId 为空 → 全部项目的回收站素材；</li>
     *   <li><b>项目级视图</b>：项目管理员，projectId 指定 → 仅该项目；</li>
     *   <li>普通成员无权查看（回收站含已删除素材的盘点信息）。</li>
     * </ul>
     *
     * <p>列表项字段：素材名/大类/删除人/删除时间/所属项目（排序：删除时间/名称/大小）。
     */
    public Map<String, Object> listRecycle(AuthContext ctx, Long projectId, String sort,
                                            int page, int size) {
        boolean sysAdmin = "SYS_ADMIN".equals(ctx.identity().globalRole());
        if (!sysAdmin) {
            // 项目级视图：必须是该项目的项目管理员
            if (projectId == null) {
                throw new AdminException(ERR_FORBIDDEN,
                        "回收站全局视图仅系统管理员可见；项目管理员请指定项目");
            }
            requireProjectAdmin(ctx, projectId);
        }
        int safeSize = size <= 0 ? 20 : Math.min(size, 200);
        int safePage = Math.max(page, 1);
        return tx.inTx(session -> {
            AssetMapper assets = session.getMapper(AssetMapper.class);
            List<Map<String, Object>> rows = assets.selectRecyclePage(projectId, sort,
                    safeSize, (safePage - 1) * safeSize);
            long total = assets.countRecycle(projectId);
            List<Map<String, Object>> items = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", cell(row, "id"));
                m.put("name", cell(row, "name"));
                m.put("type", cell(row, "type"));
                m.put("size", cell(row, "size"));
                m.put("category_name", cell(row, "category_name"));
                m.put("deleted_by", cell(row, "deleted_by"));
                m.put("deleted_by_name", cell(row, "deleted_by_name"));
                m.put("deleted_at", cell(row, "deleted_at"));
                m.put("project_id", cell(row, "project_id"));
                m.put("project_name", cell(row, "project_name"));
                items.add(m);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("list", items);
            data.put("total", total);
            data.put("page", safePage);
            data.put("size", safeSize);
            data.put("scope", sysAdmin ? "GLOBAL" : "PROJECT");
            return data;
        });
    }

    // ---------------- recycle 彻底删除 ----------------

    public Map<String, Object> purge(AuthContext ctx, long projectId, long assetId,
                                     boolean confirm) {
        if (!confirm) {
            throw new AdminException(ERR_BAD_REQUEST,
                    "缺少 confirm=true（彻底删除不可恢复，二次确认强制）");
        }
        boolean sysAdmin = "SYS_ADMIN".equals(ctx.identity().globalRole());
        if (!sysAdmin) {
            var member = tx.inTx(s -> s.getMapper(com.hermitix.domain.mapper.ProjectMemberMapper.class)
                    .selectByProjectAndUser(projectId, ctx.identity().userId()));
            if (member == null || !"PROJECT_ADMIN".equals(member.getProjectRole())) {
                throw new AdminException(ERR_FORBIDDEN,
                        "彻底删除需系统管理员（全局）或项目管理员（项目内）");
            }
        }
        long userId = ctx.identity().userId();
        return tx.inTx(session -> {
            Asset asset = session.getMapper(AssetMapper.class).selectById(assetId);
            if (asset == null || asset.getProjectId() == null || asset.getProjectId() != projectId) {
                throw new AdminException(ERR_ASSET_NOT_FOUND, "素材不存在或不属于该项目");
            }
            if (!"DELETED".equals(asset.getStatus())) {
                throw new AdminException(ERR_RECYCLED, "素材不在回收站（须先软删除）");
            }
            List<AssetVersion> versions = session.getMapper(AssetVersionMapper.class)
                    .selectByAsset(assetId);
            FileBlobMapper blobs = session.getMapper(FileBlobMapper.class);
            List<Long> purgedBlobs = new ArrayList<>();
            List<Long> keptBlobs = new ArrayList<>();
            // ① 先删版本从属行（spec-reports/meta）与版本链本体——countByBlob 才能反映「其余素材的引用」
            for (AssetVersion v : versions) {
                session.getMapper(com.hermitix.domain.mapper.AssetSpecReportMapper.class)
                        .deleteByVersion(v.getId());
                session.getMapper(com.hermitix.domain.mapper.AssetMetaMapper.class)
                        .deleteByVersion(v.getId());
            }
            session.getMapper(com.hermitix.domain.mapper.AssetVersionMapper.class)
                    .deleteByAsset(assetId);
            // ② 逐 blob 递减引用；ref 归零且全库无版本引用 → 物理删对象 + 删记录（R21 生命周期）
            for (AssetVersion v : versions) {
                if (v.getBlobId() == null) {
                    continue;
                }
                blobs.decrementRef(v.getBlobId());
                FileBlob blob = blobs.selectById(v.getBlobId());
                boolean zeroRef = blob != null && blob.getRefCount() != null && blob.getRefCount() <= 0;
                boolean noVersionRef = session.getMapper(AssetVersionMapper.class)
                        .countByBlob(v.getBlobId()) == 0;
                if (zeroRef && noVersionRef) {
                    store.deleteObject(blob.getObjectKey());
                    blobs.deleteById(v.getBlobId());
                    purgedBlobs.add(v.getBlobId());
                } else {
                    keptBlobs.add(v.getBlobId());
                }
            }
            // ③ 素材从属行（标签/锁）与素材行本体（M3 状态机终态）
            session.getMapper(com.hermitix.domain.mapper.AssetTagMapper.class)
                    .deleteByAsset(assetId);
            session.getMapper(com.hermitix.domain.mapper.AssetLockMapper.class).deleteByAsset(assetId);
            session.getMapper(AssetMapper.class).deleteById(assetId);
            auditRecorder.get().record(session, userId, "ASSET_PURGE", "ASSET", assetId,
                    projectId, "versions=" + versions.size() + " blobs_purged=" + purgedBlobs.size());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("asset_id", assetId);
            out.put("versions_purged", versions.size());
            out.put("blobs_purged", purgedBlobs);
            out.put("blobs_kept_shared", keptBlobs);
            return out;
        });
    }

    // ---------------- admin users ----------------

    public Map<String, Object> createUser(AuthContext ctx, String username, String password,
                                          String displayName, String globalRole) {
        requireSysAdmin(ctx);
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new AdminException(ERR_BAD_REQUEST, "username/password 必填");
        }
        return tx.inTx(session -> {
            if (session.getMapper(UserMapper.class).selectByUsername(username.trim()) != null) {
                throw new AdminException(ERR_BAD_REQUEST, "用户名已存在");
            }
            User u = new User();
            u.setUsername(username.trim());
            u.setPasswordHash(new com.hermitix.security.PasswordHasher(10).hash(password));
            u.setDisplayName(displayName == null ? username.trim() : displayName.trim());
            u.setGlobalRole(globalRole == null || globalRole.isBlank() ? "USER" : globalRole.trim());
            u.setStatus("ACTIVE");
            session.getMapper(UserMapper.class).insert(u);
            auditRecorder.get().record(session, ctx.identity().userId(), "USER_CREATE", "USER",
                    u.getId(), null, null);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", u.getId());
            out.put("username", u.getUsername());
            out.put("display_name", u.getDisplayName());
            out.put("global_role", u.getGlobalRole());
            out.put("status", u.getStatus());
            return out;
        });
    }

    public Map<String, Object> listUsers(AuthContext ctx, String status, int page, int size) {
        requireSysAdmin(ctx);
        int safeSize = size <= 0 ? 20 : Math.min(size, 200);
        int safePage = Math.max(page, 1);
        return tx.inTx(session -> {
            UserMapper users = session.getMapper(UserMapper.class);
            List<User> rows = users.selectPage(status == null || status.isBlank() ? null : status,
                    safeSize, (safePage - 1) * safeSize);
            long total = users.countAll(status == null || status.isBlank() ? null : status);
            List<Map<String, Object>> items = new ArrayList<>();
            for (User u : rows) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", u.getId());
                m.put("username", u.getUsername());
                m.put("display_name", u.getDisplayName());
                m.put("global_role", u.getGlobalRole());
                m.put("status", u.getStatus());
                m.put("created_at", u.getCreatedAt());
                items.add(m);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("list", items);
            data.put("total", total);
            data.put("page", safePage);
            data.put("size", safeSize);
            return data;
        });
    }

    public Map<String, Object> updateUser(AuthContext ctx, long userId, String displayName,
                                          String status, String newPassword) {
        requireSysAdmin(ctx);
        return tx.inTx(session -> {
            User u = session.getMapper(UserMapper.class).selectById(userId);
            if (u == null) {
                throw new AdminException(ERR_USER_NOT_FOUND, "用户不存在");
            }
            String action;
            if (newPassword != null && !newPassword.isBlank()) {
                u.setPasswordHash(hashPassword(newPassword));
                action = "USER_RESET_PASSWORD";
            } else if (status != null && !status.isBlank()) {
                if (!"ACTIVE".equals(status) && !"DISABLED".equals(status)) {
                    throw new AdminException(ERR_BAD_REQUEST, "status 须为 ACTIVE/DISABLED");
                }
                u.setStatus(status);
                action = "USER_UPDATE";
            } else {
                if (displayName != null && !displayName.isBlank()) {
                    u.setDisplayName(displayName.trim());
                }
                action = "USER_UPDATE";
            }
            session.getMapper(UserMapper.class).updateProfile(u.getId(), u.getDisplayName(), u.getStatus());
            auditRecorder.get().record(session, ctx.identity().userId(), action, "USER", userId, null, null);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", u.getId());
            out.put("username", u.getUsername());
            out.put("display_name", u.getDisplayName());
            out.put("global_role", u.getGlobalRole());
            out.put("status", u.getStatus());
            return out;
        });
    }

    // ---------------- admin stats ----------------

    /**
     * 存储统计（M6 F6.3；20 §5.1 GET /api/v1/admin/stats）。
     *
     * <p>口径（需求文档系统管理模块 S3 + 端侧详设 §3.9）：
     * <ul>
     *   <li>容量总览：逻辑总量（按版本累计）/ 物理占用（file_blob 去重后对象字节和）/
     *       去重节省量 = 逻辑总量 − 物理占用（M6 S3 定稿口径）；</li>
     *   <li>项目占用 Top：按 project_id 分组求和，字节数倒序；</li>
     *   <li>类型分布：12 大类分组的素材数与当前版本字节和。</li>
     * </ul>
     *
     * <p>隔离：projectId 为 null = 系统管理员全局视图；指定则仅该项目（F2.4）。
     */
    public Map<String, Object> storageStats(AuthContext ctx, Long projectId, int topLimit) {
        requireSysAdmin(ctx);
        int safeTop = topLimit <= 0 ? 10 : Math.min(topLimit, 50);
        return tx.inTx(session -> {
            StorageStatsMapper stats = session.getMapper(StorageStatsMapper.class);
            long logical = stats.logicalTotalBytes(projectId);
            long physical = stats.physicalBytes(projectId);
            // 去重节省量恒非负：物理不应大于逻辑（防御性口径，避免上游数据异常时出现负值误导）
            long saved = Math.max(0L, logical - physical);

            Map<String, Object> capacity = new LinkedHashMap<>();
            capacity.put("logical_total_bytes", logical);
            capacity.put("physical_bytes", physical);
            capacity.put("dedup_saved_bytes", saved);
            capacity.put("asset_count", stats.assetCount(projectId));
            capacity.put("version_count", stats.versionCount(projectId));

            List<Map<String, Object>> topProjects = new ArrayList<>();
            for (Map<String, Object> row : stats.topProjectsByBytes(projectId, safeTop)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("project_id", cell(row, "project_id"));
                m.put("project_name", cell(row, "project_name"));
                m.put("logical_bytes", cell(row, "logical_bytes"));
                m.put("asset_count", cell(row, "asset_count"));
                topProjects.add(m);
            }

            List<Map<String, Object>> byType = new ArrayList<>();
            for (Map<String, Object> row : stats.typeDistribution(projectId)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("type", cell(row, "type"));
                m.put("asset_count", cell(row, "asset_count"));
                m.put("current_bytes", cell(row, "current_bytes"));
                byType.add(m);
            }

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("project_id", projectId);
            data.put("capacity", capacity);
            data.put("top_projects", topProjects);
            data.put("type_distribution", byType);
            return data;
        });
    }

    /**
     * 从查询结果 Map 取值（键名大小写不敏感）。
     *
     * <p>为什么需要：JDBC 驱动的 {@code Map} 结果键名沿用数据库返回的列名大小写——
     * MySQL 返回别名原样（H2 在 MODE=MySQL 下可能返回大写）。若直接
     * {@code map.get("project_id")}，同一份代码在两种数据库上行为不同（静默取到 null）。
     * 本方法统一按小写匹配，保证跨库一致。
     */
    private static Object cell(Map<String, Object> row, String key) {
        if (row == null) {
            return null;
        }
        Object direct = row.get(key);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    // ---------------- admin audit-logs ----------------

    /**
     * 审计检索（M6 F6.2；20 §5.1 GET /api/v1/admin/audit-logs）。
     *
     * <p>口径：
     * <ul>
     *   <li>系统管理员专用（16 §3.9 P9 系统管理控制台仅系统管理员渲染）；</li>
     *   <li>按项目/用户/动作/时间窗筛选 + 分页（180 天保留期内行数无界，禁止全量返回）；</li>
     *   <li>动作值域取 dict.audit_action（值域单一事实源在 dict 表，R4）；</li>
     *   <li>只读端点——不改任何审计行（审计只增不改，19 §4.15）。</li>
     * </ul>
     */
    public Map<String, Object> listAuditLogs(AuthContext ctx, Long projectId, Long userId,
                                              String action, LocalDateTime fromTime,
                                              LocalDateTime toTime, int page, int size) {
        requireSysAdmin(ctx);
        int safeSize = size <= 0 ? 20 : Math.min(size, 200);
        int safePage = Math.max(page, 1);
        return tx.inTx(session -> {
            AuditLogMapper logs = session.getMapper(AuditLogMapper.class);
            List<AuditLog> rows = logs.selectPage(projectId, userId, action, fromTime, toTime,
                    safeSize, (safePage - 1) * safeSize);
            long total = logs.countFiltered(projectId, userId, action, fromTime, toTime);
            List<Map<String, Object>> items = new ArrayList<>();
            for (AuditLog log : rows) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", log.getId());
                m.put("user_id", log.getUserId());
                m.put("action", log.getAction());
                m.put("target_type", log.getTargetType());
                m.put("target_id", log.getTargetId());
                m.put("project_id", log.getProjectId());
                m.put("detail_json", log.getDetailJson());
                m.put("created_at", log.getCreatedAt());
                items.add(m);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("list", items);
            data.put("total", total);
            data.put("page", safePage);
            data.put("size", safeSize);
            return data;
        });
    }

    // ---------------- admin configs ----------------

    public Map<String, Object> listConfigs(AuthContext ctx) {
        requireSysAdmin(ctx);
        return tx.inTx(session -> {
            List<SystemConfig> rows = session.getMapper(SystemConfigMapper.class).selectAll();
            Map<String, Object> data = new LinkedHashMap<>();
            List<Map<String, Object>> items = new ArrayList<>();
            for (SystemConfig c : rows) {
                items.add(configRow(c));
            }
            data.put("list", items);
            data.put("total", items.size());
            return data;
        });
    }

    public Map<String, Object> updateConfig(AuthContext ctx, String key, String value) {
        requireSysAdmin(ctx);
        if (key == null || key.isBlank() || value == null) {
            throw new AdminException(ERR_BAD_REQUEST, "key/value 必填");
        }
        return tx.inTx(session -> {
            SystemConfigMapper configs = session.getMapper(SystemConfigMapper.class);
            SystemConfig existing = configs.selectByKey(key.trim());
            SystemConfig c = new SystemConfig();
            c.setKey(key.trim());
            c.setValue(value);
            c.setUpdatedBy(ctx.identity().userId());
            if (existing == null) {
                configs.insert(c);
            } else {
                configs.update(c);
            }
            auditRecorder.get().record(session, ctx.identity().userId(), "CFG_UPDATE", "CONFIG",
                    null, null, "key=" + key.trim());
            return configRow(configs.selectByKey(key.trim()));
        });
    }

    // ---------------- 工具 ----------------

    private static void requireSysAdmin(AuthContext ctx) {
        if (!"SYS_ADMIN".equals(ctx.identity().globalRole())) {
            throw new AdminException(ERR_FORBIDDEN, "需系统管理员");
        }
    }

    /**
     * 项目管理员校验（回收站项目级视图用；系统管理员亦可通过）。
     *
     * <p>口径与 {@code ProjectAuthz.requireProjectAdmin} 一致：项目成员且角色为
     * PROJECT_ADMIN；系统管理员放行（全局视图由调用方单独判定）。
     */
    private void requireProjectAdmin(AuthContext ctx, long projectId) {
        if ("SYS_ADMIN".equals(ctx.identity().globalRole())) {
            return;
        }
        ProjectMember member = tx.inTx(s -> s
                .getMapper(com.hermitix.domain.mapper.ProjectMemberMapper.class)
                .selectByProjectAndUser(projectId, ctx.identity().userId()));
        if (member == null || !"PROJECT_ADMIN".equals(member.getProjectRole())) {
            throw new AdminException(ERR_FORBIDDEN,
                    "回收站项目级视图需项目管理员或系统管理员");
        }
    }

    /** 密码哈希（与 AuthService 同 bcrypt 轮次；简化占位由 AuthService 复用，M1 统一入口）。 */
    /** 密码哈希（与 AuthService 同算法：bcrypt，轮次 10，20 §4.2 口径）。 */
    private static String hashPassword(String raw) {
        return new com.hermitix.security.PasswordHasher(10).hash(raw);
    }
    private static Map<String, Object> configRow(SystemConfig c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", c.getKey());
        m.put("value", c.getValue());
        m.put("description", c.getDescription());
        m.put("updated_by", c.getUpdatedBy());
        m.put("updated_at", c.getUpdatedAt());
        return m;
    }
}
