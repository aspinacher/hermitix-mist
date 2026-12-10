package com.hermitix.domain.model;

import java.time.LocalDateTime;

/**
 * category 目录实体（TASK-016；19 §四 V1 DDL 形状）。
 *
 * <p>uk_category(project_id, parent_id, name)——MySQL 唯一索引对 NULL 不去重，
 * **根目录（parent_id IS NULL）同名由应用层断言辅助**（V1 表注释明示）。
 */
public final class Category {

    private Long id;
    private Long projectId;
    private Long parentId;
    private String name;
    private Long createdBy;
    private LocalDateTime createdAt;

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

    public Long getParentId() {
        return parentId;
    }

    public void setParentId(Long parentId) {
        this.parentId = parentId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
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
}