package com.hermitix.domain.model;

import java.time.LocalDateTime;

/**
 * audit_log 实体（M6 审计·安全轨；19 §4.15 V1 DDL 字段级对齐）。
 *
 * <p>口径（19 §四 4.15 / 20 §5.1）：
 * <ul>
 *   <li>只增不改（保留期外置配置，02 §5.1 审计保留期）；</li>
 *   <li>user_id = 操作者（R18 追溯列，免物理外键；NOT NULL）；</li>
 *   <li>action = 动作字典码（值域以 dict.audit_action 为准，R4 反硬编码）；</li>
 *   <li>target_type = 对象类型字典码（dict.target_type）；</li>
 *   <li>detail_json = 上下文 JSON（R6：事件类型 + 对象引用 + 上下文）。</li>
 * </ul>
 */
public final class AuditLog {

    private Long id;
    private Long userId;
    private String action;
    private String targetType;
    private Long targetId;
    private Long projectId;
    private String detailJson;
    private LocalDateTime createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getAction() {
        return action;
    }

    public void setAction(String action) {
        this.action = action;
    }

    public String getTargetType() {
        return targetType;
    }

    public void setTargetType(String targetType) {
        this.targetType = targetType;
    }

    public Long getTargetId() {
        return targetId;
    }

    public void setTargetId(Long targetId) {
        this.targetId = targetId;
    }

    public Long getProjectId() {
        return projectId;
    }

    public void setProjectId(Long projectId) {
        this.projectId = projectId;
    }

    public String getDetailJson() {
        return detailJson;
    }

    public void setDetailJson(String detailJson) {
        this.detailJson = detailJson;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
