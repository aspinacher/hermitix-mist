package com.hermitix.domain.model;

import java.time.LocalDateTime;

/**
 * export_task 实体（M6 导出任务；TASK-034；19 §四 管理聚合）。
 *
 * <p>口径（需求文档系统管理模块「资产导出设计约束」）：
 * <ul>
 *   <li>导出任务化——入下载任务队列复用 F3.4 体验，客户端可见进度；</li>
 *   <li>project_id 隔离——导出严格按项目过滤；</li>
 *   <li>每次导出记审计（操作人/项目/视图类型/行数）——见 AdminService 的 ASSET_EXPORT 审计点；</li>
 *   <li>产物落临时目录，超期由自动清理任务（F6.5）回收。</li>
 * </ul>
 */
public final class ExportTask {

    private Long id;
    private Long projectId;
    private Long userId;
    private String viewType;
    private String status;
    private Integer rowCount;
    /// 导出进度百分比（0~100；视图 F 可见进度——端侧详设 §3.9）。
    private Integer progress;
    /// 进度说明（阶段提示，如 读取中 / 写出中）。
    private String progressNote;
    private String filePath;
    private String errorMsg;
    private LocalDateTime createdAt;
    private LocalDateTime finishedAt;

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

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getViewType() {
        return viewType;
    }

    public void setViewType(String viewType) {
        this.viewType = viewType;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Integer getRowCount() {
        return rowCount;
    }

    public void setRowCount(Integer rowCount) {
        this.rowCount = rowCount;
    }

    public Integer getProgress() {
        return progress;
    }

    public void setProgress(Integer progress) {
        this.progress = progress;
    }

    public String getProgressNote() {
        return progressNote;
    }

    public void setProgressNote(String progressNote) {
        this.progressNote = progressNote;
    }

    public String getFilePath() {
        return filePath;
    }

    public void setFilePath(String filePath) {
        this.filePath = filePath;
    }

    public String getErrorMsg() {
        return errorMsg;
    }

    public void setErrorMsg(String errorMsg) {
        this.errorMsg = errorMsg;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(LocalDateTime finishedAt) {
        this.finishedAt = finishedAt;
    }
}
