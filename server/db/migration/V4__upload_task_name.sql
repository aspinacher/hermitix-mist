-- V4：upload_task 增补 name 列（TASK-018 研发期重构，2026-12-07）
-- 背景：V1 §四 upload_task 无 name 列 → chunked 链路的申报名在 initiate→complete 之间丢失，
-- complete 只能以 hash 短名建素材，用户命名意图静默丢弃（设计缺陷，研发期直接重构）。
-- 口径：name 经 initiate 落 task、complete 建素材时取用；uk_asset（project/category/name）在 complete 前预检→3004。
ALTER TABLE `upload_task`
    ADD COLUMN `name` VARCHAR(255) NOT NULL COMMENT '申报素材名（complete 建素材用；uk 由 asset 侧保证）' AFTER `category_id`;