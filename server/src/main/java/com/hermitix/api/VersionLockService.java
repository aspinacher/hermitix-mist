package com.hermitix.api;

import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.AssetLockMapper;
import com.hermitix.domain.mapper.AssetMapper;
import com.hermitix.domain.mapper.AssetVersionMapper;
import com.hermitix.domain.mapper.FileBlobMapper;
import com.hermitix.domain.mapper.ProjectMapper;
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
import java.util.Map;
import java.util.function.Supplier;

/**
 * 版本与锁定领域服务（TASK-019，M4 F4.1/F4.3/F4.5；20 §5.3 版本/锁定端点）。
 *
 * <p>versions 历史（分页——版本链只增不减）；rollback（生成新版本=change_type 回滚，
 * T5 目标 blob ref_count+1，对齐 21 §三 A3：不删旧行、不改旧版本号、新版本同样待审）；
 * lock/unlock（expire 由 lock.expire-hours 计算；A4 过期锁可覆盖；解锁本人或系统管理员强制）。
 *
 * <p>错误码：1006 无权限 / 3001 业务违反 / 3002 素材锁定中 / 3005 回收站不可操作 /
 * 3007 版本冲突（uk_version 有界重试超限）/ 4002 素材不存在 / 4004 版本不存在。
 */
public final class VersionLockService {

    private static final Logger LOG = LoggerFactory.getLogger(VersionLockService.class);
    /** uk_version 冲突有界重试上限（21 §三 A1.3：超限按 3007 交客户端重取）。 */
    private static final int MAX_VERSION_RETRY = 3;

    public static final String ERR_UNAUTHORIZED = "1006";
    public static final String ERR_BUSINESS = "3001";
    public static final String ERR_LOCKED = "3002";
    public static final String ERR_RECYCLED = "3005";
    public static final String ERR_VERSION_CONFLICT = "3007";
    public static final String ERR_ASSET_NOT_FOUND = "4002";
    public static final String ERR_VERSION_NOT_FOUND = "4004";
    public static final String ERR_BAD_REQUEST = "2001";

    public static final class VersionLockException extends RuntimeException {
        private final String code;

        public VersionLockException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private final TxTemplate tx;
    private final ProjectAuthz authz;
    private final int lockExpireHours;
    private final Supplier<AuthService.AuditRecorder> auditRecorder;

    public VersionLockService(TxTemplate tx, ProjectAuthz authz, ConfigLoader config,
                             Supplier<AuthService.AuditRecorder> auditRecorder) {
        this.tx = tx;
        this.authz = authz;
        this.lockExpireHours = config.getInt("lock.expire-hours");
        this.auditRecorder = auditRecorder;
    }

    // ---------------- versions 历史（分页） ----------------

    public Map<String, Object> versionHistory(AuthContext ctx, long projectId, long assetId,
                                             int page, int size) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        int safeSize = filterSize(size);
        int safePage = Math.max(page, 1);
        return tx.inTx(session -> {
            Asset asset = requireAsset(session, projectId, assetId);
            List<AssetVersion> rows = session.getMapper(AssetVersionMapper.class)
                    .selectPageByAsset(assetId, safeSize, (safePage - 1) * safeSize);
            long total = session.getMapper(AssetVersionMapper.class).countByAsset(assetId);
            List<Map<String, Object>> items = new ArrayList<>();
            for (AssetVersion v : rows) {
                items.add(versionRow(v));
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("list", items);
            data.put("total", total);
            data.put("page", safePage);
            data.put("size", safeSize);
            data.put("current_version_id", asset.getCurrentVersionId());
            return data;
        });
    }

    // ---------------- rollback（生成新版本） ----------------

    /** 回滚到目标版本：INSERT 新版本（change_type=ROLLBACK）+ 目标 blob ref_count+1 + 更新 current 指针。 */
    public Map<String, Object> rollback(AuthContext ctx, long projectId, long assetId,
                                        int versionNo) {
        if (versionNo <= 0) {
            throw new VersionLockException(ERR_BAD_REQUEST, "版本号须为正整数");
        }
        authz.requireMemberOrSysAdmin(ctx, projectId);
        long userId = ctx.identity().userId();
        return tx.inTx(session -> {
            Asset asset = requireAsset(session, projectId, assetId);
            if ("DELETED".equals(asset.getStatus())) {
                throw new VersionLockException(ERR_RECYCLED, "回收站素材不可回滚，须先恢复");
            }
            rejectLockedByOther(session, assetId, userId);
            AssetVersionMapper versions = session.getMapper(AssetVersionMapper.class);
            AssetVersion target = null;
            for (AssetVersion v : versions.selectByAsset(assetId)) {
                if (v.getVersionNo() != null && v.getVersionNo() == versionNo) {
                    target = v;
                    break;
                }
            }
            if (target == null) {
                throw new VersionLockException(ERR_VERSION_NOT_FOUND, "版本不存在: v" + versionNo);
            }
            int nextNo = versions.selectMaxVersionNo(assetId) + 1;
            AssetVersion created = null;
            for (int attempt = 1; attempt <= MAX_VERSION_RETRY; attempt++) {
                AssetVersion v = new AssetVersion();
                v.setAssetId(assetId);
                v.setVersionNo(nextNo);
                v.setBlobId(target.getBlobId());
                v.setSize(target.getSize());
                v.setComment("回滚到 v" + versionNo);
                v.setChangeType("ROLLBACK");
                v.setStatus("PENDING");
                v.setCreatedBy(userId);
                try {
                    versions.insert(v);
                    created = v;
                    break;
                } catch (RuntimeException ex) {
                    // uk_version(asset_id, version_no) 冲突：有界重试（A1.3）
                    LOG.warn("uk_version 冲突重试 {}/{}: assetId={} versionNo={}",
                            attempt, MAX_VERSION_RETRY, assetId, nextNo);
                    nextNo = versions.selectMaxVersionNo(assetId) + 1;
                }
            }
            if (created == null) {
                throw new VersionLockException(ERR_VERSION_CONFLICT,
                        "版本号冲突（重试 " + MAX_VERSION_RETRY + " 次仍被占用），请重取");
            }
            // T5：目标 blob ref_count+1（21 §三 A3）
            session.getMapper(FileBlobMapper.class).incrementRef(target.getBlobId());
            session.getMapper(AssetMapper.class)
                    .updateCurrentVersion(assetId, target.getSize(), created.getId());
            auditRecorder.get().record(session, ctx.identity().userId(), "ASSET_ROLLBACK", "ASSET",
                    assetId, projectId, "from=v" + versionNo + " to=v" + created.getVersionNo());
            return versionRow(created);
        });
    }

    // ---------------- lock / unlock ----------------

    /** 加锁（expire=now+lock.expire-hours；他人有效锁拒 3002；本人续锁刷新；过期锁可覆盖 A4）。 */
    public Map<String, Object> lock(AuthContext ctx, long projectId, long assetId) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        long userId = ctx.identity().userId();
        return tx.inTx(session -> {
            requireAsset(session, projectId, assetId);
            AssetLockMapper locks = session.getMapper(AssetLockMapper.class);
            AssetLock valid = locks.selectValidLock(assetId);
            if (valid != null && valid.getLockedBy() != userId) {
                throw new VersionLockException(ERR_LOCKED, "素材已被他人锁定，不能加锁");
            }
            LocalDateTime expireAt = LocalDateTime.now().plusHours(lockExpireHours);
            if (valid != null) {
                locks.updateExpire(assetId, expireAt);
            } else {
                AssetLock any = locks.selectAnyLock(assetId);
                if (any != null) {
                    locks.deleteByAsset(assetId);
                }
                AssetLock lock = new AssetLock();
                lock.setAssetId(assetId);
                lock.setLockedBy(userId);
                lock.setExpireAt(expireAt);
                locks.insert(lock);
            }
            auditRecorder.get().record(session, userId, "ASSET_LOCK", "ASSET", assetId, projectId,
                    "expireHours=" + lockExpireHours);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("asset_id", assetId);
            out.put("locked_by", userId);
            out.put("expire_at", expireAt);
            return out;
        });
    }

    /** 解锁（本人或系统管理员强制；无有效锁 → 3001）。 */
    public void unlock(AuthContext ctx, long projectId, long assetId) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        long userId = ctx.identity().userId();
        tx.inTxVoid(session -> {
            requireAsset(session, projectId, assetId);
            AssetLock valid = session.getMapper(AssetLockMapper.class).selectValidLock(assetId);
            if (valid == null) {
                throw new VersionLockException(ERR_BUSINESS, "素材未锁定，无需解锁");
            }
            boolean sysAdmin = "SYS_ADMIN".equals(ctx.identity().globalRole());
            if (valid.getLockedBy() != userId && !sysAdmin) {
                throw new VersionLockException(ERR_LOCKED, "他人锁定不可解除（需锁定本人或系统管理员）");
            }
            session.getMapper(AssetLockMapper.class).deleteByAsset(assetId);
            auditRecorder.get().record(session, userId, "ASSET_UNLOCK", "ASSET", assetId, projectId, null);
        });
    }

    // ---------------- 工具 ----------------

    private static Asset requireAsset(SqlSession session, long projectId, long assetId) {
        Asset asset = session.getMapper(AssetMapper.class).selectById(assetId);
        if (asset == null || asset.getProjectId() == null || asset.getProjectId() != projectId) {
            throw new VersionLockException(ERR_ASSET_NOT_FOUND, "素材不存在或不属于该项目");
        }
        return asset;
    }

    /** 编辑类操作的锁断言：他人有效锁 → 3002（合同 3002 语义）。 */
    private static void rejectLockedByOther(SqlSession session, long assetId, long userId) {
        AssetLock valid = session.getMapper(AssetLockMapper.class).selectValidLock(assetId);
        if (valid != null && valid.getLockedBy() != userId) {
            throw new VersionLockException(ERR_LOCKED, "素材锁定中（他人持有），不能执行该操作");
        }
    }

    private static Map<String, Object> versionRow(AssetVersion v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", v.getId());
        m.put("version_no", v.getVersionNo());
        m.put("blob_id", v.getBlobId());
        m.put("size", v.getSize());
        m.put("comment", v.getComment() == null ? "" : v.getComment());
        m.put("change_type", v.getChangeType());
        m.put("status", v.getStatus());
        m.put("created_by", v.getCreatedBy());
        m.put("created_at", v.getCreatedAt());
        return m;
    }

    private static int filterSize(int size) {
        if (size <= 0) {
            return 20;
        }
        return Math.min(size, 200);
    }
}