-- =============================================================================
-- V1__init_schema.sql — hermitix-mist 初始 schema（21 表，字段级对齐 19 §四；dict 表为 R75 裁定补入，07 §1/§4 需求落位）
-- 依据：19-数据设计 §四（字段级）/§三（对象关系与物理 FK 口径）/§五（索引策略）
-- 口径：InnoDB + utf8mb4_0900_ai_ci + 中文 COMMENT（19 §七.4 规范）
--   * 追溯列（created_by/updated_by/locked_by/user_id/reviewer_id）一律不加物理外键（19 §三 尾注）
--   * R15 例外：asset.current_version_id 不建物理 FK（循环依赖，应用层保证），仅 idx_current_version
--   * R17 例外：thumbnail.blob_hash 不建物理 FK（生命周期解耦）
--   * 外键删除策略统一 ON DELETE RESTRICT：删除语义全部在应用层（用户/项目无物理删除路径，19 §三）
-- =============================================================================

-- ---------- 身份聚合（M1） ----------
CREATE TABLE `user` (
  `id`                 BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `username`           VARCHAR(64)  NOT NULL COMMENT '登录名，唯一',
  `password_hash`      VARCHAR(255) NOT NULL COMMENT '口令散列（算法与迭代参数外置配置，不写死）',
  `display_name`       VARCHAR(64)  NULL COMMENT '展示名',
  `global_role`        VARCHAR(32)  NOT NULL COMMENT '全局角色字典（系统管理员为唯一全局特权值；其余用户为普通值）',
  `status`             VARCHAR(32)  NOT NULL COMMENT '账户状态字典（活跃/禁用）',
  `last_login_at`      DATETIME(0)  NULL COMMENT '最近登录（UTC）',
  `login_fail_count`   INT          NOT NULL DEFAULT 0 COMMENT '登录连续失败计数（成功后清零；阈值外置配置，M1 异常 1 固定窗口）',
  `login_locked_until` DATETIME(0)  NULL COMMENT '锁定截止时刻（UTC；达阈值即置位，查询层 > NOW(0) 判定锁定中）',
  `created_at`         DATETIME(0)  NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '创建时间',
  `updated_at`         DATETIME(0)  NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '更新时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_username` (`username`),
  KEY `idx_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='身份聚合·聚合根（M1 账户）';

CREATE TABLE `session` (
  `id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `token`       VARCHAR(64)  NOT NULL COMMENT '会话令牌（不透明随机串 64 hex，非 JWT；签发算法外置）',
  `user_id`     BIGINT       NOT NULL COMMENT '归属用户（R1）',
  `expire_at`   DATETIME(0)  NOT NULL COMMENT '过期时刻（UTC）',
  `client_info` VARCHAR(255) NULL COMMENT '客户端标识（版本/形态，供排查）',
  `created_at`  DATETIME(0)  NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '签发时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_token` (`token`),
  KEY `idx_user` (`user_id`),
  KEY `idx_expire` (`expire_at`),
  CONSTRAINT `fk_session_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='身份聚合·实体（M1 会话）';

-- ---------- 项目聚合（M2/M3 组织 + 游戏接入） ----------
CREATE TABLE `project` (
  `id`                     BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `name`                   VARCHAR(128) NOT NULL COMMENT '项目名，全局唯一（M2 口径）',
  `description`            VARCHAR(512) NULL COMMENT '描述',
  `status`                 VARCHAR(32)  NOT NULL COMMENT '项目状态字典（活跃/归档）',
  `guest_download_enabled` TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '访客下载开关（M2 F2.3，承接 M1）',
  `created_by`             BIGINT       NOT NULL COMMENT '创建者（追溯列，R2 免外键）',
  `created_at`             DATETIME(0)  NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '创建时间',
  `updated_at`             DATETIME(0)  NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '更新时间',
  `archived_at`            DATETIME(0)  NULL COMMENT '归档时间（UTC）',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_name` (`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='项目聚合·聚合根（M2 项目）';

CREATE TABLE `project_member` (
  `project_id`   BIGINT       NOT NULL COMMENT '项目（R4），复合主键',
  `user_id`      BIGINT       NOT NULL COMMENT '成员（R3），复合主键',
  `project_role` VARCHAR(32)  NOT NULL COMMENT '项目内角色字典（项目管理员/成员/访客，M1 §1）',
  `created_by`   BIGINT       NOT NULL COMMENT '添加者（追溯列）',
  `created_at`   DATETIME(0)  NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '加入时间',
  PRIMARY KEY (`project_id`, `user_id`),
  UNIQUE KEY `uk_member` (`project_id`, `user_id`),
  KEY `idx_user` (`user_id`),
  CONSTRAINT `fk_pm_project` FOREIGN KEY (`project_id`) REFERENCES `project` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `fk_pm_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='项目聚合·实体（M2 成员关系）';

CREATE TABLE `category` (
  `id`         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `project_id` BIGINT       NOT NULL COMMENT '所属项目（R5）',
  `parent_id`  BIGINT       NULL COMMENT '父目录（R6 自引用；NULL=项目根）',
  `name`       VARCHAR(128) NOT NULL COMMENT '目录名；同项目同父下唯一',
  `created_by` BIGINT       NOT NULL COMMENT '创建者（追溯列）',
  `created_at` DATETIME(0)  NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '创建时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_category` (`project_id`, `parent_id`, `name`),
  KEY `idx_parent` (`parent_id`),
  CONSTRAINT `fk_category_project` FOREIGN KEY (`project_id`) REFERENCES `project` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `fk_category_parent` FOREIGN KEY (`parent_id`) REFERENCES `category` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='项目聚合·实体（M3 目录）；注：MySQL 唯一索引对 NULL 不去重——根目录同名由应用层断言辅助';

CREATE TABLE `tag` (
  `id`         BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
  `project_id` BIGINT      NOT NULL COMMENT '所属项目（R8）',
  `name`       VARCHAR(64) NOT NULL COMMENT '标签名，项目内唯一',
  `created_at` DATETIME(0) NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '创建时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_tag` (`project_id`, `name`),
  CONSTRAINT `fk_tag_project` FOREIGN KEY (`project_id`) REFERENCES `project` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='项目聚合·实体（M3 标签）';
-- ---------- 素材聚合（M3/M4 核心域） ----------
CREATE TABLE `asset` (
  `id`                 BIGINT         NOT NULL AUTO_INCREMENT COMMENT '主键',
  `project_id`         BIGINT         NOT NULL COMMENT '所属项目（R10；所有业务查询强制携带，01 §5.4）',
  `category_id`        BIGINT         NOT NULL COMMENT '所在目录（R7）',
  `name`               VARCHAR(255)   NOT NULL COMMENT '素材名；同项目同目录唯一（G-B02，含回收站素材）',
  `type`               VARCHAR(32)    NOT NULL COMMENT '素材类型字典（12 大类，07 v1.1）',
  `size`               BIGINT         NOT NULL COMMENT '当前版本字节数（与 current_version 冗余保持，同事务更新）',
  `description`        VARCHAR(1024)  NULL COMMENT '描述',
  `license_source`     VARCHAR(32)    NULL COMMENT '授权来源字典（THIRD_PARTY/FONT/外购 AUDIO 必填登记，其余可选，M3 v1.1）',
  `license_type`       VARCHAR(32)    NULL COMMENT '授权类型字典（自有/外购/开源/外包）',
  `license_expire_at`  DATETIME(0)    NULL COMMENT '授权到期时刻（UTC；到期前客户端提示下架风险，M5 F5.6）',
  `status`             VARCHAR(32)    NOT NULL COMMENT '素材状态字典（待审/正常/草稿/已删除[回收站]/已销毁；值域以 V2 seed 与 M3 状态机为准；软删除不释放名称）',
  `current_version_id` BIGINT         NULL COMMENT '当前版本（R15 例外：不建物理 FK，仅索引；应用层保证指向属于本素材的版本）',
  `created_by`         BIGINT         NOT NULL COMMENT '上传者（追溯列）',
  `created_at`         DATETIME(0)    NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '创建时间',
  `updated_at`         DATETIME(0)    NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '更新时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_asset` (`project_id`, `category_id`, `name`),
  KEY `idx_project_status` (`project_id`, `status`),
  KEY `idx_current_version` (`current_version_id`),
  KEY `idx_created_by` (`created_by`),
  CONSTRAINT `fk_asset_project` FOREIGN KEY (`project_id`) REFERENCES `project` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `fk_asset_category` FOREIGN KEY (`category_id`) REFERENCES `category` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='素材聚合·聚合根（M3 素材，核心表）';
CREATE TABLE `file_blob` (
  `id`         BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
  `hash`       CHAR(64)      NOT NULL COMMENT 'sha256 十六进制，全局唯一（秒传判定的唯一键）',
  `object_key` VARCHAR(512)  NOT NULL COMMENT 'RustFS 对象键（key=hash 组织规则，分段规则外置配置）',
  `size`       BIGINT        NOT NULL COMMENT '文件体字节数',
  `ref_count`  INT           NOT NULL DEFAULT 1 COMMENT '引用计数（版本引用该 blob 的数量，归零才可删）',
  `created_at` DATETIME(0)   NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '入库时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_hash` (`hash`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='处理聚合·聚合根（M3/M5 文件体）';

CREATE TABLE `asset_version` (
  `id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `asset_id`    BIGINT       NOT NULL COMMENT '所属素材（R11）',
  `version_no`  INT          NOT NULL COMMENT '版本序号，素材内单调递增（事务保证）',
  `blob_id`     BIGINT       NOT NULL COMMENT '文件体引用（R12）',
  `size`        BIGINT       NOT NULL COMMENT '该版本字节数',
  `comment`     VARCHAR(512) NULL COMMENT '版本备注',
  `change_type` VARCHAR(32)  NOT NULL COMMENT '变更类型字典（新建/更新/回滚，M4）',
  `status`      VARCHAR(32)  NOT NULL COMMENT '版本审核态字典（待审/通过/退回；遮蔽范围=该版本内容，M3 审核流）',
  `created_by`  BIGINT       NOT NULL COMMENT '提交者（追溯列）',
  `created_at`  DATETIME(0)  NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '提交时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_version` (`asset_id`, `version_no`),
  KEY `idx_blob` (`blob_id`),
  KEY `idx_status` (`status`),
  CONSTRAINT `fk_av_asset` FOREIGN KEY (`asset_id`) REFERENCES `asset` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `fk_av_blob` FOREIGN KEY (`blob_id`) REFERENCES `file_blob` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='素材聚合·实体（M4 版本）；回滚=生成新版本（change_type=回滚），版本链只增不减';

CREATE TABLE `asset_tag` (
  `asset_id`   BIGINT      NOT NULL COMMENT '素材（R9），复合主键',
  `tag_id`     BIGINT      NOT NULL COMMENT '标签（R9），复合主键',
  `created_at` DATETIME(0) NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '关联时间',
  PRIMARY KEY (`asset_id`, `tag_id`),
  KEY `idx_tag` (`tag_id`),
  CONSTRAINT `fk_at_asset` FOREIGN KEY (`asset_id`) REFERENCES `asset` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `fk_at_tag` FOREIGN KEY (`tag_id`) REFERENCES `tag` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='素材聚合·关系实体（M3 素材-标签）';

CREATE TABLE `asset_review` (
  `id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键（review_id）',
  `asset_id`    BIGINT       NOT NULL COMMENT '所属素材（R21）',
  `version_id`  BIGINT       NOT NULL COMMENT '所审版本（必填——审的是「这一版内容」，M3 审核粒度）',
  `reviewer_id` BIGINT       NOT NULL COMMENT '审核人（追溯列，免外键）',
  `result`      VARCHAR(32)  NOT NULL COMMENT '结论字典（通过/退回；值域 V2 seed）',
  `comment`     VARCHAR(512) NULL COMMENT '审核意见（退回必填）',
  `created_at`  DATETIME(0)  NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '审核时间（UTC，服务端生成）',
  PRIMARY KEY (`id`),
  KEY `idx_asset_version` (`asset_id`, `version_id`),
  CONSTRAINT `fk_review_asset` FOREIGN KEY (`asset_id`) REFERENCES `asset` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `fk_review_version` FOREIGN KEY (`version_id`) REFERENCES `asset_version` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='素材聚合·实体（M3 审核记录·业务轨）；只增不改，与 M6 审计日志双轨不可互替';

CREATE TABLE `asset_lock` (
  `asset_id`   BIGINT      NOT NULL COMMENT '被锁定素材，主键（R13，一素材唯一锁）',
  `locked_by`  BIGINT      NOT NULL COMMENT '锁定人（追溯列，免外键）',
  `expire_at`  DATETIME(0) NOT NULL COMMENT '到期时刻（UTC；时长阈值外置配置，DDL 不写死）',
  `created_at` DATETIME(0) NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '锁定时间',
  PRIMARY KEY (`asset_id`),
  KEY `idx_expire` (`expire_at`),
  CONSTRAINT `fk_lock_asset` FOREIGN KEY (`asset_id`) REFERENCES `asset` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='锁定聚合·聚合根（M4 锁定）；查询层 expire_at > NOW(0) 视为有效锁，过期行由定时任务物理清理';

CREATE TABLE `upload_task` (
  `id`            BIGINT         NOT NULL AUTO_INCREMENT COMMENT '主键',
  `sha256`        CHAR(64)       NOT NULL COMMENT '目标文件哈希（续传/秒传判定键）',
  `project_id`    BIGINT         NOT NULL COMMENT '所属项目（R20；隔离规则）',
  `category_id`   BIGINT         NOT NULL COMMENT '预检收到的目标目录（随任务落库，complete 时建素材用）',
  `user_id`       BIGINT         NOT NULL COMMENT '发起人（R20）',
  `size`          BIGINT         NOT NULL COMMENT '文件总字节数',
  `total_chunks`  INT            NOT NULL COMMENT '分块总数（块大小外置配置）',
  `chunk_bitmap`  VARBINARY(1024) NOT NULL COMMENT '分块完成位图（8192 块上限；隐身上限=块数×块大小，4MB 块对应 32GB 单文件——超限先 ALTER 扩容列再施工，21 §三 A1）',
  `status`        VARCHAR(32)    NOT NULL COMMENT '任务状态字典（上传中/已完成/已过期）',
  `expire_at`     DATETIME(0)    NOT NULL COMMENT '任务过期时刻（断点续传窗口，阈值外置）',
  `created_at`    DATETIME(0)    NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '创建时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_sha_user` (`sha256`, `user_id`),
  KEY `idx_expire` (`expire_at`),
  CONSTRAINT `fk_ut_project` FOREIGN KEY (`project_id`) REFERENCES `project` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `fk_ut_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='上传任务实体·聚合根（M3 上传任务）；位图更新为幂等按位 OR（重传安全）';
CREATE TABLE `asset_meta` (
  `id`         BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
  `version_id` BIGINT        NOT NULL COMMENT '所属版本，唯一（R16）',
  `meta_json`  JSON          NULL COMMENT '类型相关扩展元数据（键集随素材类型，外置字典）',
  `width`      INT           NULL COMMENT '冗余列（图像/视频宽，像素）',
  `height`     INT           NULL COMMENT '冗余列（图像/视频高，像素）',
  `duration`   DECIMAL(12,3) NULL COMMENT '冗余列（音视频时长，秒）',
  `created_at` DATETIME(0)   NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '落库时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_version` (`version_id`),
  CONSTRAINT `fk_meta_version` FOREIGN KEY (`version_id`) REFERENCES `asset_version` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='处理聚合·实体（M5 素材元数据）';

CREATE TABLE `thumbnail` (
  `id`         BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
  `blob_hash`  CHAR(64)      NOT NULL COMMENT '源文件哈希（R17 例外：不建物理 FK，生命周期解耦）',
  `spec`       VARCHAR(64)   NOT NULL COMMENT '规格字典码（如预览/网格两档，尺寸外置配置）',
  `object_key` VARCHAR(512)  NOT NULL COMMENT 'RustFS 对象键',
  `created_at` DATETIME(0)   NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '生成时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_thumbnail` (`blob_hash`, `spec`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='处理聚合·实体（M5 缩略图）；同源同规格唯一，重复生成即覆盖语义';

CREATE TABLE `asset_spec_report` (
  `id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `version_id`  BIGINT       NOT NULL COMMENT '所属版本（随版本留存，M5 F5.4；R22）',
  `rule_code`   VARCHAR(64)  NOT NULL COMMENT '规则码（规则集外置 M6 F6.4 托管，值域不入 DDL）',
  `level`       VARCHAR(32)  NOT NULL COMMENT '结论字典（通过/警告/拒绝）',
  `detail_json` JSON         NULL COMMENT '明细（实测值/阈值/规则条目快照）',
  `resolved`    TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '拒绝档是否已解决（重新上传新版本重跑后由新版本报告替代）',
  `created_at`  DATETIME(0)  NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '校验时间（UTC）',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_version_rule` (`version_id`, `rule_code`),
  KEY `idx_version_level` (`version_id`, `level`, `resolved`),
  CONSTRAINT `fk_spec_version` FOREIGN KEY (`version_id`) REFERENCES `asset_version` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='处理聚合·实体（M5 技术规范校验报告·随版本留存）；每版本每规则一行，R1 可分发判定输入载体';

CREATE TABLE `audit_log` (
  `id`           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `user_id`      BIGINT       NOT NULL COMMENT '操作者（R18，追溯列免外键）',
  `action`       VARCHAR(64)  NOT NULL COMMENT '动作字典（登录/上传/删除/锁定/解锁/审核/配置变更…，V2 seed）',
  `target_type`  VARCHAR(32)  NULL COMMENT '对象类型字典（asset/version/project/user/config…）',
  `target_id`    BIGINT       NULL COMMENT '对象 ID（target_type 为空时为空，如登录）',
  `project_id`   BIGINT       NULL COMMENT '归属项目（R19；跨项目操作为空）',
  `detail_json`  JSON         NULL COMMENT '上下文（R6 口径：事件类型+对象引用+上下文 JSON）',
  `created_at`   DATETIME(0)  NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '发生时间（UTC）',
  PRIMARY KEY (`id`),
  KEY `idx_project_time` (`project_id`, `created_at`),
  KEY `idx_user_time` (`user_id`, `created_at`),
  KEY `idx_target` (`target_type`, `target_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='管理聚合·聚合根（M6 审计）；只增不删，保留期外置配置（02 §5.1）';

CREATE TABLE `dict` (
  `dict_type`   VARCHAR(64)  NOT NULL COMMENT '字典类型（asset_type/global_role/project_role/asset_status/audit_action/…，契约见 V2 seed）',
  `dict_code`   VARCHAR(64)  NOT NULL COMMENT '字典码（稳定标识，英文大写约定；如 ART2D/SYS_ADMIN/ACTIVE）',
  `label`       VARCHAR(128) NOT NULL COMMENT '展示名（中文 label，随值域外置）',
  `parent_code` VARCHAR(64)  NULL COMMENT '父码（子类挂大类用，如 2D 美术子类挂 ART2D；NULL=顶级）',
  `sort_no`     INT          NOT NULL DEFAULT 0 COMMENT '同类型内排序',
  `extra_json`  JSON         NULL COMMENT '扩展属性（典型格式/预览能力分档等，按类型）',
  `enabled`     TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '是否启用（停用即从值域过滤，不物理删）',
  `created_at`  DATETIME(0)  NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '创建时间',
  PRIMARY KEY (`dict_type`, `dict_code`),
  KEY `idx_type_parent` (`dict_type`, `parent_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='管理聚合·字典表（07 §1/§4 需求落位：全部枚举值域种子入此表，反硬编码；新增类型经管理端扩展不发版）';
CREATE TABLE `system_config` (
  `key`         VARCHAR(128) NOT NULL COMMENT '配置键，主键（键名登记见 01 §11.5）',
  `value`       TEXT         NOT NULL COMMENT '配置值（JSON/标量文本）',
  `description` VARCHAR(512) NULL COMMENT '键说明（键名字典外置的登记位）',
  `updated_by`  BIGINT       NOT NULL COMMENT '最后修改者（追溯列）',
  `updated_at`  DATETIME(0)  NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '修改时间',
  PRIMARY KEY (`key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='管理聚合·实体（M6 系统配置，按 key）';

CREATE TABLE `game` (
  `id`         BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
  `game_code`  VARCHAR(64)   NOT NULL COMMENT '游戏业务唯一键（游戏方提供的稳定标识）',
  `name`       VARCHAR(128)  NOT NULL COMMENT '游戏显示名',
  `project_id` BIGINT        NOT NULL COMMENT '绑定项目（1:1 已裁定：每游戏对应一个项目；N:M 需求出现时走 CR 扩 game_project 关联表，13 演进纪律）',
  `status`     VARCHAR(32)   NOT NULL COMMENT '状态字典（启用/停用）',
  `remark`     VARCHAR(512)  NULL COMMENT '备注（接入方联系信息等）',
  `created_by` BIGINT        NOT NULL COMMENT '创建人（追溯列，免外键）',
  `created_at` DATETIME(0)   NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '创建时间（UTC）',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_game_code` (`game_code`),
  UNIQUE KEY `uk_game_project` (`project_id`),
  CONSTRAINT `fk_game_project` FOREIGN KEY (`project_id`) REFERENCES `project` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='项目聚合·实体（游戏接入映射单位）；1:1 绑定唯一项目（R23）';

CREATE TABLE `api_key` (
  `id`            BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
  `game_id`       BIGINT        NOT NULL COMMENT '所属游戏（R24）',
  `key_hash`      CHAR(64)      NOT NULL COMMENT '密钥 SHA-256 散列（明文仅创建时返回一次，不落库不日志）',
  `key_prefix`    VARCHAR(16)   NOT NULL COMMENT '展示前缀（hk_xxxx 前 8 位，便于人工核对）',
  `status`        VARCHAR(32)   NOT NULL COMMENT '状态字典（启用/已吊销）',
  `expire_at`     DATETIME(0)   NULL COMMENT '过期时刻（UTC；NULL=不过期，查询层过滤）',
  `last_used_at`  DATETIME(0)   NULL COMMENT '最近调用时刻（UTC；API 调用不写审计流水，以此收敛使用痕迹）',
  `last_used_ip`  VARCHAR(64)   NULL COMMENT '最近调用来源 IP',
  `remark`        VARCHAR(512)  NULL COMMENT '用途备注',
  `created_by`    BIGINT        NOT NULL COMMENT '签发人（系统管理员，追溯列）',
  `created_at`    DATETIME(0)   NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '签发时间（UTC）',
  `revoked_at`    DATETIME(0)   NULL COMMENT '吊销时间（UTC；吊销即时生效，查询层 status+expire_at 双判定）',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_key_hash` (`key_hash`),
  KEY `idx_game_id` (`game_id`),
  KEY `idx_status_expire` (`status`, `expire_at`),
  CONSTRAINT `fk_key_game` FOREIGN KEY (`game_id`) REFERENCES `game` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='项目聚合·实体（游戏服务端鉴权密钥）；A7 校验：uk 碰撞即拒签';
