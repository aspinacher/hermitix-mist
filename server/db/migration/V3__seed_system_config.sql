-- ============================================================================
-- V3__seed_system_config.sql — system_config 运行时配置种子（TASK-010 冒烟必需扩充）。
-- 口径（20 §4.5）：version 端点值全部读 system_config；V1/V2 未含 release.* 键种子，
-- 导致 version 端点恒 5001（四端点不全通）。本脚本补种子（只增数据、不动 schema）。
-- 取值与 01 §11.5 注册表/application.yml 模板默认一致（单一事实源在 yml，本表为运行期镜像）。
-- ============================================================================

INSERT INTO `system_config` (`key`, `value`, `description`, `updated_by`) VALUES
  ('release.current-version', '0.1.0-SNAPSHOT', '当前版本（V3 种子，与 application.yml 模板默认一致）', 1),
  ('release.min-compatible-version', '0.1.0-SNAPSHOT', '最低兼容版本（V3 种子）', 1),
  ('release.dist-base-url', 'http://127.0.0.1:8760/dist', '客户端分发基址（V3 种子；dev01 冒烟期指向本机）', 1);