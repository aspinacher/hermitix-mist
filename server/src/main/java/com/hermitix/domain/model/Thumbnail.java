package com.hermitix.domain.model;

import java.time.LocalDateTime;

/**
 * thumbnail 实体（TASK-022；19 §4.14 V1 DDL：M5 缩略图，同源同规格唯一）。
 */
public final class Thumbnail {

    private Long id;
    private String blobHash;
    private String spec;
    private String objectKey;
    private LocalDateTime createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getBlobHash() {
        return blobHash;
    }

    public void setBlobHash(String blobHash) {
        this.blobHash = blobHash;
    }

    public String getSpec() {
        return spec;
    }

    public void setSpec(String spec) {
        this.spec = spec;
    }

    public String getObjectKey() {
        return objectKey;
    }

    public void setObjectKey(String objectKey) {
        this.objectKey = objectKey;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}