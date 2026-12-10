package com.hermitix.domain.model;

import java.time.LocalDateTime;

/**
 * asset_lock 锁定实体（TASK-017/019；19 §四 V1 DDL：asset_id 主键，一素材唯一锁）。
 */
public final class AssetLock {

    private Long assetId;
    private Long lockedBy;
    private LocalDateTime expireAt;
    private LocalDateTime createdAt;

    public Long getAssetId() {
        return assetId;
    }

    public void setAssetId(Long assetId) {
        this.assetId = assetId;
    }

    public Long getLockedBy() {
        return lockedBy;
    }

    public void setLockedBy(Long lockedBy) {
        this.lockedBy = lockedBy;
    }

    public LocalDateTime getExpireAt() {
        return expireAt;
    }

    public void setExpireAt(LocalDateTime expireAt) {
        this.expireAt = expireAt;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}