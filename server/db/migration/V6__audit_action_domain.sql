-- =============================================================================
-- V6__audit_action_domain.sql — 审计动作值域补齐（M6 F6.2 必记七类 + 可配关闭类）
--
-- 依据：
--   * 19 §4.15 audit_log.action = 动作字典（值域以 dict 为准）
--   * 20 §5.1 GET /api/v1/admin/audit-logs（按动作筛选）
--   * 01 §8.4 R4（dict 全外置：值域走迁移种子，不写入代码常量）
--   * 02 §7.2 审计覆盖（部署方案 190 行：登录/登出、上传/下载、权限变更、
--     锁定/强制解锁、删除/恢复、授权信息变更、审核动作）
--
-- 背景（TASK-032 审计轨真落地）：
--   实现层此前使用 ASSET_UPDATE / USER_CREATE / CATEGORY_CREATE 等 24 个
--   「实体_动作」码，但 dict.audit_action 只种子了 9 个粗粒度码——值域两侧不一致，
--   表现为「审计动作筛选界面无法按实现实际写入的码过滤」。
--   本迁移把 dict.audit_action 补齐为实现实际写入的完整值域（含既有 9 码，
--   保持向后兼容），使「值域单一事实源」落在 dict 表而非代码常量。
--
-- 注：本脚本只增数据，不动表结构（不改 audit_log DDL）。
-- =============================================================================

INSERT INTO `dict` (`dict_type`, `dict_code`, `label`, `parent_code`, `sort_no`, `extra_json`, `enabled`) VALUES
-- ---- 既有 9 码（V2 种子，保持不变，ensure 幂等） ----
('audit_action', 'LOGIN', '登录', NULL, 1, NULL, 1),
('audit_action', 'LOGOUT', '登出', NULL, 2, NULL, 1),
('audit_action', 'UPLOAD', '上传', NULL, 3, NULL, 1),
('audit_action', 'DOWNLOAD', '下载', NULL, 4, NULL, 1),
('audit_action', 'DELETE', '删除', NULL, 5, NULL, 1),
('audit_action', 'LOCK', '锁定', NULL, 6, NULL, 1),
('audit_action', 'UNLOCK', '解锁', NULL, 7, NULL, 1),
('audit_action', 'REVIEW', '审核', NULL, 8, NULL, 1),
('audit_action', 'CONFIG_CHANGE', '配置变更', NULL, 9, NULL, 1),
-- ---- 细粒度动作（实现层实际写入码；parent_code 挂既有粗粒度码，形成两级视图） ----
('audit_action', 'PASSWORD_CHANGE', '口令修改', 'CONFIG_CHANGE', 10, NULL, 1),
('audit_action', 'USER_CREATE', '账户创建', 'CONFIG_CHANGE', 11, NULL, 1),
('audit_action', 'USER_UPDATE', '账户编辑', 'CONFIG_CHANGE', 12, NULL, 1),
('audit_action', 'USER_RESET_PASSWORD', '账户重置口令', 'CONFIG_CHANGE', 13, NULL, 1),
('audit_action', 'PROJECT_CREATE', '项目创建', 'CONFIG_CHANGE', 14, NULL, 1),
('audit_action', 'PROJECT_UPDATE', '项目设置修改', 'CONFIG_CHANGE', 15, NULL, 1),
('audit_action', 'PROJECT_ARCHIVE', '项目归档', 'CONFIG_CHANGE', 16, NULL, 1),
('audit_action', 'MEMBER_ADD', '成员添加', 'CONFIG_CHANGE', 17, NULL, 1),
('audit_action', 'MEMBER_ROLE', '成员角色变更', 'CONFIG_CHANGE', 18, NULL, 1),
('audit_action', 'MEMBER_REMOVE', '成员移出', 'CONFIG_CHANGE', 19, NULL, 1),
('audit_action', 'CATEGORY_CREATE', '目录创建', 'CONFIG_CHANGE', 20, NULL, 1),
('audit_action', 'CATEGORY_UPDATE', '目录编辑', 'CONFIG_CHANGE', 21, NULL, 1),
('audit_action', 'CATEGORY_DELETE', '目录删除', 'DELETE', 22, NULL, 1),
('audit_action', 'TAG_CREATE', '标签创建', 'CONFIG_CHANGE', 23, NULL, 1),
('audit_action', 'TAG_DELETE', '标签删除', 'DELETE', 24, NULL, 1),
('audit_action', 'ASSET_UPDATE', '素材信息编辑', 'CONFIG_CHANGE', 25, NULL, 1),
('audit_action', 'ASSET_DELETE', '素材软删除', 'DELETE', 26, NULL, 1),
('audit_action', 'ASSET_SOFT_DELETE', '素材批量软删除', 'DELETE', 27, NULL, 1),
('audit_action', 'ASSET_RESTORE', '素材恢复', 'CONFIG_CHANGE', 28, NULL, 1),
('audit_action', 'ASSET_PURGE', '素材彻底删除', 'DELETE', 29, NULL, 1),
('audit_action', 'ASSET_ROLLBACK', '版本回滚', 'CONFIG_CHANGE', 30, NULL, 1),
('audit_action', 'ASSET_LOCK', '素材加锁', 'LOCK', 31, NULL, 1),
('audit_action', 'ASSET_UNLOCK', '素材解锁', 'UNLOCK', 32, NULL, 1),
('audit_action', 'ASSET_UPLOAD', '素材上传', 'UPLOAD', 33, NULL, 1),
('audit_action', 'ASSET_DOWNLOAD', '素材下载', 'DOWNLOAD', 34, NULL, 1),
('audit_action', 'ASSET_REVIEW', '素材审核', 'REVIEW', 35, NULL, 1),
('audit_action', 'GAME_CREATE', '游戏创建', 'CONFIG_CHANGE', 36, NULL, 1),
('audit_action', 'API_KEY_ISSUE', '密钥签发', 'CONFIG_CHANGE', 37, NULL, 1),
('audit_action', 'API_KEY_ROTATE', '密钥轮换', 'CONFIG_CHANGE', 38, NULL, 1),
('audit_action', 'API_KEY_REVOKE', '密钥吊销', 'CONFIG_CHANGE', 39, NULL, 1)
ON DUPLICATE KEY UPDATE
  `label` = VALUES(`label`),
  `parent_code` = VALUES(`parent_code`),
  `sort_no` = VALUES(`sort_no`),
  `enabled` = VALUES(`enabled`);
