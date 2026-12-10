package com.hermitix.api;

import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.AssetLockMapper;
import com.hermitix.domain.mapper.AssetMapper;
import com.hermitix.domain.mapper.AssetTagMapper;
import com.hermitix.domain.mapper.AssetVersionMapper;
import com.hermitix.domain.mapper.CategoryMapper;
import com.hermitix.domain.mapper.TagMapper;
import com.hermitix.domain.model.Asset;
import com.hermitix.domain.model.AssetLock;
import com.hermitix.domain.model.AssetVersion;
import com.hermitix.net.AuthContext;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 素材领域服务（TASK-017，M3 F3.2/F3.3/F3.5/F3.7；20 §5.3 素材端点）。
 *
 * <p>端点：列表（动态筛选+分页）/详情（当前版本+元数据）/编辑（改名/移动/描述/标签）/
 * 软删除（进回收站 status=DELETED，**被锁定素材拒 3002**，裁定 12 §7.21）/恢复。
 * 不变量：uk_asset(project_id, category_id, name)（含回收站素材——软删除不释放名称）；
 * 查询强制 project_id 隔离（01 §5.4）。
 *
 * <p>错误码：1006 无权限 / 3001 业务违反 / 3002 素材锁定中 / 3004 名称占用 /
 * 3005 回收站资源不可操作 / 4002 素材不存在；2001 参数缺失。
 */
public final class AssetService {

    private static final Logger LOG = LoggerFactory.getLogger(AssetService.class);

    public static final String ERR_UNAUTHORIZED = "1006";
    public static final String ERR_BUSINESS = "3001";
    public static final String ERR_LOCKED = "3002";
    public static final String ERR_NAME_TAKEN = "3004";
    public static final String ERR_RECYCLED = "3005";
    /** 场景 28/R3：乐观并发版本游标冲突（409，响应携带 current_version_id）。 */
    public static final String ERR_VERSION_CONFLICT = "3007";
    public static final String ERR_ASSET_NOT_FOUND = "4002";
    public static final String ERR_BAD_REQUEST = "2001";

    public static final class AssetServiceException extends RuntimeException {
        private final String code;
        private final Map<String, Object> data;

        public AssetServiceException(String code, String message) {
            this(code, message, null);
        }

        public AssetServiceException(String code, String message, Map<String, Object> data) {
            super(message);
            this.code = code;
            this.data = data;
        }

        public String code() {
            return code;
        }

        public Map<String, Object> data() {
            return data;
        }
    }

    private final TxTemplate tx;
    private final ProjectAuthz authz;
    private final Supplier<AuthService.AuditRecorder> auditRecorder;

    public AssetService(TxTemplate tx, ProjectAuthz authz,
                       Supplier<AuthService.AuditRecorder> auditRecorder) {
        this.tx = tx;
        this.authz = authz;
        this.auditRecorder = auditRecorder;
    }

    /** 列表筛选条件（20 §5.3 GET /assets：projectId/categoryId/tag/kw/type/状态/授权临期）。 */
    public record AssetFilter(Long categoryId, String type, String status, String kw,
                             Long tagId, Integer licenseExpireInDays, String sort) {
    }

    // ---------------- 列表/详情 ----------------

    /** 项目素材列表（成员视角；默认排除回收站 DELETED——recycled=true 时只看回收站）。 */
    public Map<String, Object> list(AuthContext ctx, long projectId, AssetFilter filter,
                                   int page, int size) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        int safeSize = filterSize(size);
        int safePage = Math.max(page, 1);
        int offset = (safePage - 1) * safeSize;
        Long categoryId = filter.categoryId();
        String type = trimToNull(filter.type());
        String kw = filter.kw() == null || filter.kw().isBlank()
                ? null : "%" + filter.kw().trim() + "%";
        LocalDateTime expireBefore = filter.licenseExpireInDays() == null || filter.licenseExpireInDays() <= 0
                ? null : LocalDateTime.now().plusDays(filter.licenseExpireInDays());
        String status = trimToNull(filter.status());
        Long tagId = filter.tagId();
        return tx.inTx(session -> {
            if (session.getMapper(com.hermitix.domain.mapper.ProjectMapper.class)
                    .selectById(projectId) == null) {
                throw new AssetServiceException(ERR_ASSET_NOT_FOUND, "项目不存在");
            }
            AssetMapper assets = session.getMapper(AssetMapper.class);
            boolean licenseExpiring = expireBefore != null;
            String sort = trimToNull(filter.sort());
            if (sort != null && !"name_asc".equals(sort) && !"size_desc".equals(sort)) {
                sort = null; // 非白名单排序键回退默认（updated_at DESC）
            }
            List<Asset> rows = assets.selectPageByProject(projectId, categoryId, type, status,
                    kw, expireBefore, licenseExpiring, tagId, sort, safeSize, offset);
            long total = assets.countByProject(projectId, categoryId, type, status, kw,
                    expireBefore, licenseExpiring, tagId);
            List<Map<String, Object>> items = new ArrayList<>();
            for (Asset a : rows) {
                items.add(assetRow(session, a));
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("list", items);
            data.put("total", total);
            data.put("page", safePage);
            data.put("size", safeSize);
            return data;
        });
    }

    /** 素材详情（当前版本+元数据；回收站素材可读——列表/详情不拒，写操作拒）。 */
    public Map<String, Object> detail(AuthContext ctx, long projectId, long assetId) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        return tx.inTx(session -> {
            Asset asset = requireAsset(session, projectId, assetId);
            Map<String, Object> data = assetRow(session, asset);
            if (asset.getCurrentVersionId() != null) {
                AssetVersion v = session.getMapper(AssetVersionMapper.class)
                        .selectById(asset.getCurrentVersionId());
                if (v != null) {
                    Map<String, Object> cur = new LinkedHashMap<>();
                    cur.put("id", v.getId());
                    cur.put("version_no", v.getVersionNo());
                    cur.put("size", v.getSize());
                    cur.put("status", v.getStatus());
                    cur.put("comment", v.getComment() == null ? "" : v.getComment());
                    data.put("current_version", cur);
                }
            }
            List<Object> tags = new ArrayList<>();
            for (Long tid : session.getMapper(AssetTagMapper.class).selectTagIdsByAsset(assetId)) {
                tags.add(tid);
            }
            data.put("tag_ids", tags);
            return data;
        });
    }

    // ---------------- 编辑/删除/恢复 ----------------

    /** 信息编辑（改名/移动目录/描述/标签替换）。 */
    public Map<String, Object> update(AuthContext ctx, long projectId, long assetId,
                                     String name, Long categoryId, String description,
                                     List<Long> tagIds, Long lastSeenVersion,
                                     String licenseSource, String licenseType, java.time.LocalDateTime licenseExpireAt) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        if (name == null || name.isBlank()) {
            throw new AssetServiceException(ERR_BAD_REQUEST, "素材名必填");
        }
        if (categoryId == null) {
            throw new AssetServiceException(ERR_BAD_REQUEST, "目录必填");
        }
        String trimmed = name.trim();
        return tx.inTx(session -> {
            Asset asset = requireAsset(session, projectId, assetId);
            // 场景 28/R3 版本游标单一来源：乐观并发基线仅服务端下发，409 携带当前版本号（3007）
            if (lastSeenVersion != null && !lastSeenVersion.equals(asset.getCurrentVersionId())) {
                Map<String, Object> conflict = new LinkedHashMap<>();
                conflict.put("current_version_id", asset.getCurrentVersionId());
                throw new AssetServiceException(ERR_VERSION_CONFLICT, "版本已推进（乐观并发冲突，请刷新后重试）", conflict);
            }
            if ("DELETED".equals(asset.getStatus())) {
                throw new AssetServiceException(ERR_RECYCLED, "回收站素材不可编辑，须先恢复");
            }
            AssetMapper assets = session.getMapper(AssetMapper.class);
            // 目标目录须同项目（4003 语义并入 4002？按 20 §3.4：目录不存在=4003）
            com.hermitix.domain.model.Category cat = session.getMapper(CategoryMapper.class)
                    .selectById(categoryId);
            if (cat == null || cat.getProjectId() == null || cat.getProjectId() != projectId) {
                throw new AssetServiceException(ERR_BAD_REQUEST, "目标目录不存在或不属于该项目");
            }
            Asset same = assets.selectByUk(projectId, categoryId, trimmed);
            if (same != null && !same.getId().equals(assetId)) {
                throw new AssetServiceException(ERR_NAME_TAKEN, "同项目同目录下已存在同名素材（含回收站）");
            }
            assets.updateInfo(assetId, projectId, categoryId, trimmed,
                    description == null ? null : description.trim(),
                    licenseSource, licenseType, licenseExpireAt);
            replaceTags(session, projectId, assetId, tagIds);
            auditRecorder.get().record(session, ctx.identity().userId(), "ASSET_UPDATE", "ASSET",
                    assetId, projectId, null);
            return assetRow(session, assets.selectById(assetId));
        });
    }

    /**
     * 软删除（进回收站 status=DELETED；不释放名称）。
     *
     * <p>锁语义（2026-12-07 TASK-019 重构对齐）：锁只挡他人——持锁人本人可删自己的锁定素材
     * （合同 3002 触发条件=「编辑**他人**锁定素材」；与 rollback/unlock 的本人优先口径一致）。
     */
    public void softDelete(AuthContext ctx, long projectId, long assetId) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        long userId = ctx.identity().userId();
        tx.inTxVoid(session -> {
            Asset asset = requireAsset(session, projectId, assetId);
            if ("DELETED".equals(asset.getStatus())) {
                throw new AssetServiceException(ERR_RECYCLED, "素材已在回收站");
            }
            AssetLock lock = session.getMapper(AssetLockMapper.class).selectValidLock(assetId);
            if (lock != null && lock.getLockedBy() != userId) {
                throw new AssetServiceException(ERR_LOCKED, "素材被他人锁定中，不能删除");
            }
            // TASK-037：软删除写入回收站元数据（删除人 + 删除时刻——列表项字段）
            session.getMapper(AssetMapper.class).markDeleted(assetId, projectId, userId);
            auditRecorder.get().record(session, userId, "ASSET_DELETE", "ASSET", assetId,
                    projectId, null);
        });
    }

    /** 回收站恢复（DELETED → NORMAL）。 */
    public void restore(AuthContext ctx, long projectId, long assetId) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        tx.inTxVoid(session -> {
            Asset asset = requireAsset(session, projectId, assetId);
            if (!"DELETED".equals(asset.getStatus())) {
                throw new AssetServiceException(ERR_BUSINESS, "素材不在回收站，无需恢复");
            }
            // M3 异常 11：恢复遇名称被占用（仅数据迁移场景）→ 显式失败并提示联系项目管理员，
            // 不撞唯一约束抛 SQL 错（uk_asset=(project_id,category_id,name)）。
            Asset existing = session.getMapper(AssetMapper.class)
                    .selectByUk(projectId, asset.getCategoryId(), asset.getName());
            if (existing != null && !existing.getId().equals(assetId)) {
                throw new AssetServiceException(ERR_NAME_TAKEN,
                        "恢复失败：同目录下已有同名素材，请联系项目管理员处理");
            }
            // TASK-037：恢复时清空回收站元数据
            session.getMapper(AssetMapper.class).markRestored(assetId, projectId);
            auditRecorder.get().record(session, ctx.identity().userId(), "ASSET_RESTORE", "ASSET",
                    assetId, projectId, null);
        });
    }

    /** TASK-028：批量操作（移动/打标签/删除；逐项报告部分失败——F3.8 场景 40）。 */
    public Map<String, Object> batch(AuthContext ctx, long projectId, String action,
                                     List<Long> assetIds, Long categoryId, Long tagId) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        if (action == null || assetIds == null || assetIds.isEmpty()) {
            throw new AssetServiceException(ERR_BAD_REQUEST, "action 与 asset_ids 必填");
        }
        if (!"move".equals(action) && !"tag".equals(action) && !"delete".equals(action)) {
            throw new AssetServiceException(ERR_BAD_REQUEST, "action 须为 move/tag/delete");
        }
        if ("move".equals(action) && categoryId == null) {
            throw new AssetServiceException(ERR_BAD_REQUEST, "批量移动需 category_id");
        }
        if ("tag".equals(action) && tagId == null) {
            throw new AssetServiceException(ERR_BAD_REQUEST, "批量打标签需 tag_id");
        }
        return tx.inTx(session -> {
            if (session.getMapper(com.hermitix.domain.mapper.ProjectMapper.class)
                    .selectById(projectId) == null) {
                throw new AssetServiceException(ERR_ASSET_NOT_FOUND, "项目不存在");
            }
            if ("tag".equals(action) && session.getMapper(com.hermitix.domain.mapper.TagMapper.class)
                    .selectById(tagId) == null) {
                throw new AssetServiceException(ERR_BAD_REQUEST, "标签不存在或不属于该项目");
            }
            if ("move".equals(action) && session.getMapper(CategoryMapper.class)
                    .selectById(categoryId) == null) {
                throw new AssetServiceException(ERR_BAD_REQUEST, "目标目录不存在");
            }
            AssetMapper assets = session.getMapper(AssetMapper.class);
            com.hermitix.domain.mapper.AssetTagMapper tags = session.getMapper(com.hermitix.domain.mapper.AssetTagMapper.class);
            List<Map<String, Object>> results = new ArrayList<>();
            int ok = 0;
            int fail = 0;
            for (Long id : assetIds) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("asset_id", id);
                try {
                    Asset asset = session.getMapper(AssetMapper.class).selectById(id);
                    if (asset == null || asset.getProjectId() == null || asset.getProjectId() != projectId) {
                        throw new AssetServiceException(ERR_ASSET_NOT_FOUND, "素材不存在或不属于该项目");
                    }
                    switch (action) {
                        case "move" -> {
                            if ("DELETED".equals(asset.getStatus())) {
                                throw new AssetServiceException(ERR_RECYCLED, "回收站素材不可移动");
                            }
                            Asset same = assets.selectByUk(projectId, categoryId, asset.getName());
                            if (same != null && !same.getId().equals(id)) {
                                throw new AssetServiceException(ERR_NAME_TAKEN, "目标目录存在同名素材");
                            }
                            assets.updateCategoryOnly(id, projectId, categoryId);
                        }
                        case "tag" -> {
                            if ("DELETED".equals(asset.getStatus())) {
                                throw new AssetServiceException(ERR_RECYCLED, "回收站素材不可打标签");
                            }
                            tags.insert(id, tagId);
                        }
                        default -> {
                            if ("DELETED".equals(asset.getStatus())) {
                                throw new AssetServiceException(ERR_RECYCLED, "素材已在回收站");
                            }
                            assets.updateStatusScoped(id, projectId, "DELETED");
                            auditRecorder.get().record(session, ctx.identity().userId(), "ASSET_SOFT_DELETE",
                                    "ASSET", id, projectId, null);
                        }
                    }
                    ok++;
                    item.put("ok", true);
                } catch (AssetServiceException ex) {
                    fail++;
                    item.put("ok", false);
                    item.put("code", ex.code());
                    item.put("message", ex.getMessage());
                }
                results.add(item);
            }
            auditRecorder.get().record(session, ctx.identity().userId(),
                    "ASSET_BATCH_" + action.toUpperCase(), "ASSET", null,
                    projectId, "total=" + assetIds.size() + " ok=" + ok + " fail=" + fail);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("action", action);
            data.put("total", assetIds.size());
            data.put("ok", ok);
            data.put("fail", fail);
            data.put("results", results);
            return data;
        });
    }
    // ---------------- 工具 ----------------

    private static Asset requireAsset(SqlSession session, long projectId, long assetId) {
        Asset asset = session.getMapper(AssetMapper.class).selectById(assetId);
        if (asset == null || asset.getProjectId() == null || asset.getProjectId() != projectId) {
            throw new AssetServiceException(ERR_ASSET_NOT_FOUND, "素材不存在或不属于该项目");
        }
        return asset;
    }

    /** 标签集合替换（差量：删多余 + 插新增；仅接收项目内标签）。 */
    private static void replaceTags(SqlSession session, long projectId, long assetId,
                                   List<Long> tagIds) {
        AssetTagMapper assetTags = session.getMapper(AssetTagMapper.class);
        TagMapper tags = session.getMapper(TagMapper.class);
        List<Long> current = assetTags.selectTagIdsByAsset(assetId);
        List<Long> target = tagIds == null ? List.of() : tagIds;
        for (Long tid : target) {
            if (tid == null) {
                continue;
            }
            com.hermitix.domain.model.Tag t = tags.selectById(tid);
            if (t == null || t.getProjectId() == null || t.getProjectId() != projectId) {
                throw new AssetServiceException(ERR_BAD_REQUEST, "标签 " + tid + " 不存在或不属于该项目");
            }
        }
        for (Long tid : current) {
            if (!target.contains(tid)) {
                assetTags.deleteByAssetAndTag(assetId, tid);
            }
        }
        for (Long tid : target) {
            if (tid != null && !current.contains(tid)) {
                assetTags.insert(assetId, tid);
            }
        }
    }

    private static Map<String, Object> assetRow(SqlSession session, Asset a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.getId());
        m.put("project_id", a.getProjectId());
        m.put("category_id", a.getCategoryId());
        m.put("name", a.getName());
        m.put("type", a.getType());
        m.put("size", a.getSize());
        m.put("description", a.getDescription() == null ? "" : a.getDescription());
        m.put("license_source", a.getLicenseSource());
        m.put("license_type", a.getLicenseType());
        m.put("license_expire_at", a.getLicenseExpireAt());
        m.put("status", a.getStatus());
        m.put("current_version_id", a.getCurrentVersionId());
        m.put("created_by", a.getCreatedBy());
        m.put("updated_at", a.getUpdatedAt());
        return m;
    }

    private static int filterSize(int size) {
        if (size <= 0) {
            return 20;
        }
        return Math.min(size, 200);
    }

    private static String trimToNull(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        return s.trim().toUpperCase(Locale.ROOT);
    }
}