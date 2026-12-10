package com.hermitix.api;

import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.AssetMapper;
import com.hermitix.domain.mapper.AssetReviewMapper;
import com.hermitix.domain.mapper.AssetVersionMapper;
import com.hermitix.domain.mapper.ProjectMemberMapper;
import com.hermitix.domain.model.Asset;
import com.hermitix.domain.model.AssetReview;
import com.hermitix.domain.model.AssetVersion;
import com.hermitix.net.AuthContext;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 审核领域服务（TASK-020，M3 F3.10；20 §5.3 审核三端点）。
 *
 * <p>权限矩阵（03 §4 F3.10 审核流设计约束）：审核（通过/退回）= 项目管理员（项目内）+ 系统管理员（全局）；
 * 自审禁止（审核人不得是版本上传者）；粒度按版本（version_id 必填）；
 * 审核记录只增不改，与 M6 审计日志双轨不可互替。
 *
 * <p>错误码：2001 参数缺失 / 3001 业务违反 / 3006 审核流状态不允许 /
 * 4002 素材不存在 / 4004 版本不存在。
 */
public final class ReviewService {

    private static final Logger LOG = LoggerFactory.getLogger(ReviewService.class);

    public static final String ERR_BAD_REQUEST = "2001";
    public static final String ERR_BUSINESS = "3001";
    public static final String ERR_REVIEW_STATE = "3006";
    public static final String ERR_ASSET_NOT_FOUND = "4002";
    public static final String ERR_VERSION_NOT_FOUND = "4004";

    public static final class ReviewException extends RuntimeException {
        private final String code;

        public ReviewException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private final TxTemplate tx;
    private final ProjectAuthz authz;
    private final Supplier<AuthService.AuditRecorder> auditRecorder;

    public ReviewService(TxTemplate tx, ProjectAuthz authz,
                        Supplier<AuthService.AuditRecorder> auditRecorder) {
        this.tx = tx;
        this.authz = authz;
        this.auditRecorder = auditRecorder;
    }

    /**
     * 审核提交（通过/退回）。result=APPROVED 时版本转 APPROVED；REJECTED 时转 REJECTED（意见必填）。
     *
     * @param versionNo 所审版本号（按版本审核粒度，03 §4）
     * @param result    APPROVED / REJECTED
     * @param comment   审核意见（退回必填）
     */
    public Map<String, Object> submit(AuthContext ctx, long projectId, long assetId,
                                      int versionNo, String result, String comment,
                                      String annotations) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        if (versionNo <= 0) {
            throw new ReviewException(ERR_BAD_REQUEST, "版本号须为正整数");
        }
        String normalized = result == null ? "" : result.trim().toUpperCase(Locale.ROOT);
        if (!"APPROVED".equals(normalized) && !"REJECTED".equals(normalized)) {
            throw new ReviewException(ERR_BAD_REQUEST, "审核结论须为 APPROVED 或 REJECTED");
        }
        if ("REJECTED".equals(normalized) && (comment == null || comment.isBlank())) {
            throw new ReviewException(ERR_BAD_REQUEST, "退回必须填写审核意见");
        }
        // TASK-030：评审批注（图上标注 JSON 数组）——非空时校验可解析，随 review 留存只增不改
        String ann = annotations == null || annotations.isBlank() ? null : annotations.trim();
        if (ann != null) {
            try {
                com.fasterxml.jackson.databind.JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(ann);
                if (!node.isArray()) {
                    throw new ReviewException(ERR_BAD_REQUEST, "annotations 须为 JSON 数组");
                }
            } catch (ReviewException e) {
                throw e;
            } catch (Exception e) {
                throw new ReviewException(ERR_BAD_REQUEST, "annotations 不是合法 JSON");
            }
        }
        long userId = ctx.identity().userId();
        boolean sysAdmin = "SYS_ADMIN".equals(ctx.identity().globalRole());
        if (!sysAdmin) {
            String role = tx.inTx(s -> {
                var m = s.getMapper(ProjectMemberMapper.class).selectByProjectAndUser(projectId, userId);
                return m == null ? null : m.getProjectRole();
            });
            if (role == null || !"PROJECT_ADMIN".equals(role)) {
                throw new ReviewException(ERR_REVIEW_STATE, "无审核权（需项目管理员或系统管理员）");
            }
        }
        return tx.inTx(session -> {
            Asset asset = requireAsset(session, projectId, assetId);
            AssetVersionMapper versions = session.getMapper(AssetVersionMapper.class);
            AssetVersion target = null;
            for (AssetVersion v : versions.selectByAsset(assetId)) {
                if (v.getVersionNo() != null && v.getVersionNo() == versionNo) {
                    target = v;
                    break;
                }
            }
            if (target == null) {
                throw new ReviewException(ERR_VERSION_NOT_FOUND, "版本不存在: v" + versionNo);
            }
            if (target.getCreatedBy() != null && target.getCreatedBy() == userId) {
                throw new ReviewException(ERR_REVIEW_STATE, "不能审核本人上传的版本（自审禁止）");
            }
            if (!"PENDING".equals(target.getStatus())) {
                throw new ReviewException(ERR_REVIEW_STATE,
                        "版本当前状态 " + target.getStatus() + "，不允许重复审核");
            }
            AssetReview review = new AssetReview();
            review.setAssetId(assetId);
            review.setVersionId(target.getId());
            review.setReviewerId(userId);
            review.setResult(normalized);
            review.setComment(comment == null || comment.isBlank() ? null : comment.trim());
            review.setAnnotations(ann);
            session.getMapper(AssetReviewMapper.class).insert(review);
            versions.updateStatus(target.getId(), normalized);
            auditRecorder.get().record(session, userId, "ASSET_REVIEW", "ASSET", assetId,
                    projectId, "version=v" + versionNo + " result=" + normalized);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("review_id", review.getId());
            out.put("asset_id", assetId);
            out.put("version_id", target.getId());
            out.put("version_no", versionNo);
            out.put("result", normalized);
            if (ann != null) {
                out.put("annotations", ann);
            }
            out.put("version_status", normalized);
            return out;
        });
    }
    /** 审核记录查询（某素材全版本审核史；分页）。 */
    public Map<String, Object> history(AuthContext ctx, long projectId, long assetId,
                                       int page, int size) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        int safeSize = filterSize(size);
        int safePage = Math.max(page, 1);
        return tx.inTx(session -> {
            requireAsset(session, projectId, assetId);
            AssetReviewMapper reviews = session.getMapper(AssetReviewMapper.class);
            List<AssetReview> rows = reviews.selectPageByAsset(assetId, safeSize,
                    (safePage - 1) * safeSize);
            long total = reviews.countByAsset(assetId);
            List<Map<String, Object>> items = new ArrayList<>();
            for (AssetReview r : rows) {
                items.add(reviewRow(r));
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("list", items);
            data.put("total", total);
            data.put("page", safePage);
            data.put("size", safeSize);
            return data;
        });
    }

    /** 待审队列（审核权角色；分页）。系统管理员全局视图；项目管理员仅其管理项目。 */
    public Map<String, Object> pending(AuthContext ctx, int page, int size) {
        long userId = ctx.identity().userId();
        boolean sysAdmin = "SYS_ADMIN".equals(ctx.identity().globalRole());
        List<Long> projectIds = null;
        if (!sysAdmin) {
            projectIds = tx.inTx(s -> s.getMapper(ProjectMemberMapper.class)
                    .selectAdminProjectIds(userId));
            if (projectIds.isEmpty()) {
                throw new ReviewException(ERR_REVIEW_STATE, "无审核权（需项目管理员或系统管理员）");
            }
        }
        final List<Long> scope = projectIds;
        int safeSize = filterSize(size);
        int safePage = Math.max(page, 1);
        return tx.inTx(session -> {
            AssetReviewMapper reviews = session.getMapper(AssetReviewMapper.class);
            List<AssetVersion> rows = reviews.selectPendingPage(scope, safeSize,
                    (safePage - 1) * safeSize);
            long total = reviews.countPending(scope);
            List<Map<String, Object>> items = new ArrayList<>();
            for (AssetVersion v : rows) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("version_id", v.getId());
                m.put("asset_id", v.getAssetId());
                m.put("asset_name", v.getAssetName());
                m.put("project_id", v.getProjectId());
                m.put("version_no", v.getVersionNo());
                m.put("size", v.getSize());
                m.put("created_by", v.getCreatedBy());
                m.put("created_at", v.getCreatedAt());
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

    private static Asset requireAsset(SqlSession session, long projectId, long assetId) {
        Asset asset = session.getMapper(AssetMapper.class).selectById(assetId);
        if (asset == null || asset.getProjectId() == null || asset.getProjectId() != projectId) {
            throw new ReviewException(ERR_ASSET_NOT_FOUND, "素材不存在或不属于该项目");
        }
        return asset;
    }

    private static Map<String, Object> reviewRow(AssetReview r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("asset_id", r.getAssetId());
        m.put("version_id", r.getVersionId());
        m.put("reviewer_id", r.getReviewerId());
        m.put("result", r.getResult());
        m.put("comment", r.getComment() == null ? "" : r.getComment());
        m.put("annotations", r.getAnnotations() == null ? "" : r.getAnnotations());
        m.put("created_at", r.getCreatedAt());
        return m;
    }

    private static int filterSize(int size) {
        if (size <= 0) {
            return 20;
        }
        return Math.min(size, 200);
    }
}
