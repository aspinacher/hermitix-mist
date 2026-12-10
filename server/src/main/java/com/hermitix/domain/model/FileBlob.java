package com.hermitix.domain.model;

import java.time.LocalDateTime;

/**
 * file_blob 文件体实体（TASK-018；19 §四 V1 DDL 形状）。
 *
 * <p>uk_hash(hash)——sha256 全局唯一（秒传判定键）；ref_count 归零才可物理删。
 */
public final class FileBlob {

    private Long id;
    private String hash;
    private String objectKey;
    private Long size;
    private Integer refCount;
    private LocalDateTime createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getHash() {
        return hash;
    }

    public void setHash(String hash) {
        this.hash = hash;
    }

    public String getObjectKey() {
        return objectKey;
    }

    public void setObjectKey(String objectKey) {
        this.objectKey = objectKey;
    }

    public Long getSize() {
        return size;
    }

    public void setSize(Long size) {
        this.size = size;
    }

    public Integer getRefCount() {
        return refCount;
    }

    public void setRefCount(Integer refCount) {
        this.refCount = refCount;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}