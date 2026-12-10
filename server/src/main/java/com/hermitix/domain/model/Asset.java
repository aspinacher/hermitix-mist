package com.hermitix.domain.model;

import java.time.LocalDateTime;

/**
 * asset 实体（19 §4.8 字段级，M0 最小 CRUD 子集）。
 * uk_asset=(project_id,category_id,name)（G-B02，含回收站占位）；
 * current_version_id 无物理 FK（R15 例外，应用层保证）。
 */
public final class Asset {

    private Long id;
    private Long projectId;
    private Long categoryId;
    private String name;
    private String type;
    private Long size;
    private String description;
    private String licenseSource;
    private String licenseType;
    private LocalDateTime licenseExpireAt;
    private String status;
    /// 软删除操作者（回收站列表项「删除人」；恢复/彻底删除后清空）。
    private Long deletedBy;
    /// 软删除时刻（回收站列表项「删除时间」+ 排序键；恢复/彻底删除后清空）。
    private java.time.LocalDateTime deletedAt;
    private Long currentVersionId;
    private Long createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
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

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public Long getSize() {
        return size;
    }

    public void setSize(Long size) {
        this.size = size;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getLicenseSource() {
        return licenseSource;
    }

    public void setLicenseSource(String licenseSource) {
        this.licenseSource = licenseSource;
    }

    public String getLicenseType() {
        return licenseType;
    }

    public void setLicenseType(String licenseType) {
        this.licenseType = licenseType;
    }

    public LocalDateTime getLicenseExpireAt() {
        return licenseExpireAt;
    }

    public void setLicenseExpireAt(LocalDateTime licenseExpireAt) {
        this.licenseExpireAt = licenseExpireAt;
    }

    public String getStatus() {
        return status;
    }

    public Long getDeletedBy() {
        return deletedBy;
    }

    public void setDeletedBy(Long deletedBy) {
        this.deletedBy = deletedBy;
    }

    public java.time.LocalDateTime getDeletedAt() {
        return deletedAt;
    }

    public void setDeletedAt(java.time.LocalDateTime deletedAt) {
        this.deletedAt = deletedAt;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Long getCurrentVersionId() {
        return currentVersionId;
    }

    public void setCurrentVersionId(Long currentVersionId) {
        this.currentVersionId = currentVersionId;
    }

    public Long getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(Long createdBy) {
        this.createdBy = createdBy;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}