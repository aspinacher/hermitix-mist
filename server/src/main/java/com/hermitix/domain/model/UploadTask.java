package com.hermitix.domain.model;

import java.time.LocalDateTime;

/**
 * upload_task 上传任务实体（TASK-018；19 §四 V1 DDL 形状）。
 *
 * <p>uk_sha_user(sha256, user_id)——同一用户同一文件仅一个进行中任务（续传锚点）；
 * chunk_bitmap 为 VARBINARY(1024)（8192 块上限），按位 OR 幂等更新。
 */
public final class UploadTask {

    private Long id;
    private String sha256;
    private Long projectId;
    private Long categoryId;
    private String name;
    private Long userId;
    private Long size;
    private Integer totalChunks;
    private byte[] chunkBitmap;
    private String status;
    private LocalDateTime expireAt;
    private LocalDateTime createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getSha256() {
        return sha256;
    }

    public void setSha256(String sha256) {
        this.sha256 = sha256;
    }

    public Long getProjectId() {
        return projectId;
    }

    public void setProjectId(Long projectId) {
        this.projectId = projectId;
    }

    public Long getCategoryId() {
        return categoryId;
    }

    public void setCategoryId(Long categoryId) {
        this.categoryId = categoryId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public Long getSize() {
        return size;
    }

    public void setSize(Long size) {
        this.size = size;
    }

    public Integer getTotalChunks() {
        return totalChunks;
    }

    public void setTotalChunks(Integer totalChunks) {
        this.totalChunks = totalChunks;
    }

    public byte[] getChunkBitmap() {
        return chunkBitmap;
    }

    public void setChunkBitmap(byte[] chunkBitmap) {
        this.chunkBitmap = chunkBitmap;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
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