package com.hermitix.domain.model;

import java.time.LocalDateTime;

/**
 * asset_review 审核记录实体（TASK-020；19 §四 V1 DDL：业务轨，只增不改）。
 *
 * <p>与 M6 审计日志双轨不可互替（03 §4 F3.10 审核流设计约束）；
 * result 值域 V2 seed asset_review_result = APPROVED/REJECTED。
 */
public final class AssetReview {

    private Long id;
    private Long assetId;
    private Long versionId;
    private Long reviewerId;
    private String result;
    private String comment;
    /** 评审批注（图上标注 JSON 数组文本；随 review 留存只增不改）。 */
    private String annotations;
    private LocalDateTime createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getAssetId() {
        return assetId;
    }

    public void setAssetId(Long assetId) {
        this.assetId = assetId;
    }

    public Long getVersionId() {
        return versionId;
    }

    public void setVersionId(Long versionId) {
        this.versionId = versionId;
    }

    public Long getReviewerId() {
        return reviewerId;
    }

    public void setReviewerId(Long reviewerId) {
        this.reviewerId = reviewerId;
    }

    public String getResult() {
        return result;
    }

    public void setResult(String result) {
        this.result = result;
    }

    public String getComment() {
        return comment;
    }

    public void setComment(String comment) {
        this.comment = comment;
    }

    public String getAnnotations() {
        return annotations;
    }

    public void setAnnotations(String annotations) {
        this.annotations = annotations;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}