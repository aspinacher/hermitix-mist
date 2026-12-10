package com.hermitix.domain.model;

import java.time.LocalDateTime;

/**
 * asset_spec_report 实体（TASK-022；19 §4.18 V1 DDL：M5 技术规范校验报告，随版本留存）。
 *
 * <p>每版本每规则一行（uk_version_rule）；level = 通过/警告/拒绝（V2 seed
 * asset_spec_report_level）；resolved = 拒绝档是否已由新版本替代。
 */
public final class AssetSpecReport {

    private Long id;
    private Long versionId;
    private String ruleCode;
    private String level;
    private String detailJson;
    private Boolean resolved;
    private LocalDateTime createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getVersionId() {
        return versionId;
    }

    public void setVersionId(Long versionId) {
        this.versionId = versionId;
    }

    public String getRuleCode() {
        return ruleCode;
    }

    public void setRuleCode(String ruleCode) {
        this.ruleCode = ruleCode;
    }

    public String getLevel() {
        return level;
    }

    public void setLevel(String level) {
        this.level = level;
    }

    public String getDetailJson() {
        return detailJson;
    }

    public void setDetailJson(String detailJson) {
        this.detailJson = detailJson;
    }

    public Boolean getResolved() {
        return resolved;
    }

    public void setResolved(Boolean resolved) {
        this.resolved = resolved;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}