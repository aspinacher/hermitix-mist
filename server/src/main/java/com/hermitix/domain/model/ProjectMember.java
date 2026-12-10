package com.hermitix.domain.model;

import java.time.LocalDateTime;

/**
 * project_member 成员实体（TASK-015，M2 项目聚合成员；19 §四 V1 对齐）。
 *
 * <p>V1 DDL 形状（复合主键，无自增 id）：(project_id, user_id) 主键 + uk_member；
 * 角色列名 project_role；created_by 为追溯列（NOT NULL）。
 * 不变量（02 §5）：项目至少一名有效管理员（移除/降级/禁用三路径均拒）。
 */
public final class ProjectMember {

    private Long projectId;
    private Long userId;
    private String projectRole;
    private Long createdBy;
    private LocalDateTime createdAt;

    public Long getProjectId() {
        return projectId;
    }

    public void setProjectId(Long projectId) {
        this.projectId = projectId;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getProjectRole() {
        return projectRole;
    }

    public void setProjectRole(String projectRole) {
        this.projectRole = projectRole;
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