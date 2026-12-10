package com.hermitix.domain.model;

import java.time.LocalDateTime;

/**
 * tag 标签实体（TASK-016；19 §四 V1 DDL 形状）。
 * uk_tag(project_id, name)——项目内唯一（DB 约束，冲突即 3004）。
 */
public final class Tag {

    private Long id;
    private Long projectId;
    private String name;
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

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}