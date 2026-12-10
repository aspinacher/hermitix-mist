-- =============================================================================
-- V7__export_task_and_templates.sql — 资产导出任务表 + 导出模板种子（TASK-034，M6 F6.3）
--
-- 依据：
--   * 需求文档/系统管理模块.md §「资产导出设计约束」（导出三视图/模板配置/
--     权限边界/大数据量治理/文件规范/审计）
--   * 20 §5.1 POST /api/v1/admin/exports + GET /api/v1/admin/exports/{taskId}
--   * 02 §5.1 配置清单（全部外置；模板存 SystemConfig，缺失显式失败不兜底）
--   * 19 §四 管理聚合（export_task 实体；DDL 只增不减）
--
-- 说明：此前仓库无任何导出/下载任务基础设施（upload_task 是唯一任务表），
-- 故本次补建 export_task 表——导出任务化（入下载队列复用 F3.4 体验）。
-- =============================================================================

CREATE TABLE `export_task` (
  `id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键（导出任务句柄）',
  `project_id`  BIGINT       NOT NULL COMMENT '所属项目（R20；导出严格按项目隔离）',
  `user_id`     BIGINT       NOT NULL COMMENT '发起人（R20 追溯列，免外键）',
  `view_type`   VARCHAR(32)  NOT NULL COMMENT '导出视图（ASSETS/VERSIONS/LICENSES 三视图）',
  `status`      VARCHAR(32)  NOT NULL COMMENT '任务状态（RUNNING/DONE/FAILED）',
  `row_count`   INT          NOT NULL DEFAULT 0 COMMENT '导出行数（审计记录用）',
  `file_path`   VARCHAR(512) NULL COMMENT '产物本地路径（临时目录，F6.5 超期清理）',
  `error_msg`   VARCHAR(512) NULL COMMENT '失败原因（FAILED 时）',
  `created_at`  DATETIME(0)  NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '创建时间（UTC）',
  `finished_at` DATETIME(0)  NULL COMMENT '完成时间（UTC）',
  PRIMARY KEY (`id`),
  KEY `idx_project_time` (`project_id`, `created_at`),
  KEY `idx_user_time` (`user_id`, `created_at`),
  CONSTRAINT `fk_et_project` FOREIGN KEY (`project_id`) REFERENCES `project` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='管理聚合·实体（M6 导出任务；任务化入下载队列，复用 F3.4 体验）';

-- 导出模板种子（SystemConfig 托管；固定核心列 + 可配扩展列）
-- 口径：模板缺失时显式失败，不内置默认模板兜底（反硬编码）——故此处提供基线模板，
--       但应用层仍按「请求模板键 → 查 system_config → 缺失即 2001」执行。
INSERT INTO `system_config` (`key`, `value`, `description`, `updated_by`) VALUES
('export.template.assets', '{"view":"ASSETS","fixed_columns":["id","name","type","category","tags","license_status","current_version_no","size"],"optional_columns":["description","created_at","updated_at"]}', '资产清单导出模板（固定核心列 + 可配扩展列；JSON）', 1),
('export.template.versions', '{"view":"VERSIONS","fixed_columns":["asset_id","asset_name","version_no","change_type","created_by","created_at","size","hash_prefix"],"optional_columns":["comment"]}', '版本历史导出模板（固定核心列 + 可配扩展列；JSON）', 1),
('export.template.licenses', '{"view":"LICENSES","fixed_columns":["asset_id","asset_name","license_source","license_type","license_expire_at","expiry_status"],"optional_columns":["project_id"]}', '授权台账导出模板（固定核心列 + 可配扩展列；JSON）', 1);
