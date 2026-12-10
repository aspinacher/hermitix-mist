-- =============================================================================
-- V8__asset_recycle_metadata.sql — 素材回收站元数据（TASK-037，M6 F6.1 回收站视图）
--
-- 依据：
--   * 端侧详设 §3.10 回收站（P10）列表项字段：素材名/大类/**删除人**/**删除时间**/所属项目
--   * 原型 端侧原型.html 视图 I：删除人 · 删除时间 · 所属项目（项目级/全局双视图）
--   * 19 §四 管理聚合（asset 为素材聚合实体；DDL 只增不减）
--
-- 背景：此前 asset 表只有 status 字段承载软删除，**删除人与删除时间无处可取**
-- （audit_log 有 ASSET_DELETE 审计行，但那是安全轨流水，不是素材自身的状态元数据；
--   回收站列表按删除时间排序/按删除人展示需要素材侧的可查字段）。
-- 本脚本补两列，软删除时写入、恢复/彻底删除后清空。
-- =============================================================================

ALTER TABLE `asset`
  ADD COLUMN `deleted_by` BIGINT NULL COMMENT '软删除操作者（R20 追溯列，免物理外键；恢复/彻底删除后清空）' AFTER `status`,
  ADD COLUMN `deleted_at` DATETIME(0) NULL COMMENT '软删除时刻（UTC；恢复/彻底删除后清空；回收站按此排序）' AFTER `deleted_by`;

-- 回收站列表查询索引：按项目 + 删除时间倒序
CREATE INDEX `idx_asset_recycle` ON `asset` (`project_id`, `deleted_at`);
