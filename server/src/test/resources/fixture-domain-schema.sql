CREATE TABLE `user` (
  id BIGINT NOT NULL AUTO_INCREMENT,
  username VARCHAR(64) NOT NULL,
  password_hash VARCHAR(255) NOT NULL,
  display_name VARCHAR(64) NULL,
  global_role VARCHAR(32) NOT NULL,
  status VARCHAR(32) NOT NULL,
  last_login_at TIMESTAMP NULL,
  login_fail_count INT NOT NULL DEFAULT 0,
  login_locked_until TIMESTAMP NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  CONSTRAINT uk_username UNIQUE (username)
);

CREATE TABLE `session` (
  id BIGINT NOT NULL AUTO_INCREMENT,
  token VARCHAR(64) NOT NULL,
  user_id BIGINT NOT NULL,
  expire_at TIMESTAMP NOT NULL,
  client_info VARCHAR(255) NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  CONSTRAINT uk_token UNIQUE (token)
);

CREATE TABLE `project` (
  id BIGINT NOT NULL AUTO_INCREMENT,
  name VARCHAR(128) NOT NULL,
  description VARCHAR(512) NULL,
  status VARCHAR(32) NOT NULL,
  guest_download_enabled TINYINT NOT NULL DEFAULT 0,
  created_by BIGINT NOT NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  archived_at TIMESTAMP NULL,
  PRIMARY KEY (id),
  CONSTRAINT uk_project_name UNIQUE (name)
);


CREATE TABLE `project_member` (
  project_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  project_role VARCHAR(32) NOT NULL,
  created_by BIGINT NOT NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (project_id, user_id),
  CONSTRAINT uk_member UNIQUE (project_id, user_id),
  KEY idx_user (user_id)
);


CREATE TABLE `asset` (
  id BIGINT NOT NULL AUTO_INCREMENT,
  project_id BIGINT NOT NULL,
  category_id BIGINT NOT NULL,
  name VARCHAR(255) NOT NULL,
  type VARCHAR(32) NOT NULL,
  size BIGINT NOT NULL,
  description VARCHAR(1024) NULL,
  license_source VARCHAR(32) NULL,
  license_type VARCHAR(32) NULL,
  license_expire_at TIMESTAMP NULL,
  status VARCHAR(32) NOT NULL,
  deleted_by BIGINT NULL,
  deleted_at TIMESTAMP NULL,
  current_version_id BIGINT NULL,
  created_by BIGINT NOT NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  CONSTRAINT uk_asset UNIQUE (project_id, category_id, name)
);

CREATE TABLE `asset_version` (
  id BIGINT NOT NULL AUTO_INCREMENT,
  asset_id BIGINT NOT NULL,
  version_no INT NOT NULL,
  blob_id BIGINT NOT NULL,
  size BIGINT NOT NULL,
  comment VARCHAR(512) NULL,
  change_type VARCHAR(32) NOT NULL,
  status VARCHAR(32) NOT NULL,
  created_by BIGINT NOT NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  CONSTRAINT uk_version UNIQUE (asset_id, version_no)
);

CREATE TABLE `system_config` (
  `key` VARCHAR(128) NOT NULL,
  `value` TEXT NOT NULL,
  `description` VARCHAR(512) NULL,
  `updated_by` BIGINT NOT NULL,
  `updated_at` TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`key`)
);

-- ---- TASK-032 fixture 追加（audit_log 审计表，V1 原文复制） ----
CREATE TABLE `audit_log` (
  `id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `user_id`     BIGINT       NOT NULL COMMENT '操作者（R18，追溯列免外键）',
  `action`      VARCHAR(64)  NOT NULL COMMENT '动作字典（登录/上传/删除/锁定/解锁/审核/配置变更…，V2 seed）',
  `target_type` VARCHAR(32)  NULL COMMENT '对象类型字典（asset/version/project/user/config…）',
  `target_id`   BIGINT       NULL COMMENT '对象 ID（target_type 为空时为空，如登录）',
  `project_id`  BIGINT       NULL COMMENT '归属项目（R19；跨项目操作为空）',
  `detail_json` JSON         NULL COMMENT '上下文（R6 口径：事件类型+对象引用+上下文 JSON）',
  `created_at`  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发生时间（UTC）',
  PRIMARY KEY (`id`)
);

-- ---- TASK-034 fixture 追加（export_task 导出任务表，V7 原文复制） ----
CREATE TABLE `export_task` (
  `id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键（导出任务句柄）',
  `project_id`  BIGINT       NOT NULL COMMENT '所属项目（R20；导出严格按项目隔离）',
  `user_id`     BIGINT       NOT NULL COMMENT '发起人（R20 追溯列，免外键）',
  `view_type`   VARCHAR(32)  NOT NULL COMMENT '导出视图（ASSETS/VERSIONS/LICENSES 三视图）',
  `status`      VARCHAR(32)  NOT NULL COMMENT '任务状态（RUNNING/DONE/FAILED）',
  `row_count`   INT          NOT NULL DEFAULT 0 COMMENT '导出行数（审计记录用）',
  `progress`      INT          NOT NULL DEFAULT 0 COMMENT '导出进度百分比（0~100）',
  `progress_note` VARCHAR(128) NULL COMMENT '进度说明（阶段提示）',
  `file_path`   VARCHAR(512) NULL COMMENT '产物本地路径（临时目录，F6.5 超期清理）',
  `error_msg`   VARCHAR(512) NULL COMMENT '失败原因（FAILED 时）',
  `created_at`  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（UTC）',
  `finished_at` TIMESTAMP    NULL COMMENT '完成时间（UTC）',
  PRIMARY KEY (`id`),
  KEY `idx_project_time` (`project_id`, `created_at`),
  KEY `idx_user_time` (`user_id`, `created_at`)
);

-- version fixture rows (20 s4.5: values read from system_config)
INSERT INTO `system_config` (`key`, `value`, `description`, `updated_by`) VALUES
  ('release.current-version', '0.1.0-SNAPSHOT', 'fixture', 1),
  ('release.min-compatible-version', '0.1.0-SNAPSHOT', 'fixture', 1),
  ('release.dist-base-url', 'http://127.0.0.1:8760/dist', 'fixture', 1);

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

CREATE TABLE `asset_tag` (
  `asset_id`   BIGINT      NOT NULL COMMENT '素材（R9），复合主键',
  `tag_id`     BIGINT      NOT NULL COMMENT '标签（R9），复合主键',
  `created_at` DATETIME(0) NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '关联时间',
  PRIMARY KEY (`asset_id`, `tag_id`),
  KEY `idx_tag` (`tag_id`),
  CONSTRAINT `fk_at_asset` FOREIGN KEY (`asset_id`) REFERENCES `asset` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `fk_at_tag` FOREIGN KEY (`tag_id`) REFERENCES `tag` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='素材聚合·关系实体（M3 素材-标签）';

CREATE TABLE `asset_lock` (
  `asset_id`   BIGINT      NOT NULL COMMENT '被锁定素材，主键（R13，一素材唯一锁）',
  `locked_by`  BIGINT      NOT NULL COMMENT '锁定人（追溯列，免外键）',
  `expire_at`  DATETIME(0) NOT NULL COMMENT '到期时刻（UTC；时长阈值外置配置，DDL 不写死）',
  `created_at` DATETIME(0) NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '锁定时间',
  PRIMARY KEY (`asset_id`),
  KEY `idx_lock_expire` (`expire_at`),
  CONSTRAINT `fk_lock_asset` FOREIGN KEY (`asset_id`) REFERENCES `asset` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='锁定聚合·聚合根（M4 锁定）；查询层 expire_at > NOW(0) 视为有效锁，过期行由定时任务物理清理';

CREATE TABLE `upload_task` (
  `id`            BIGINT         NOT NULL AUTO_INCREMENT COMMENT '主键',
  `sha256`        CHAR(64)       NOT NULL COMMENT '目标文件哈希（续传/秒传判定键）',
  `project_id`    BIGINT         NOT NULL COMMENT '所属项目（R20；隔离规则）',
  `category_id`   BIGINT         NOT NULL COMMENT '预检收到的目标目录（随任务落库，complete 时建素材用）',
  `name`          VARCHAR(255)   NOT NULL COMMENT '申报素材名（V4 增补；complete 建素材用）',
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

CREATE TABLE `asset_review` (
  `id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键（review_id）',
  `asset_id`    BIGINT       NOT NULL COMMENT '所属素材（R21）',
  `version_id`  BIGINT       NOT NULL COMMENT '所审版本（必填——审的是「这一版内容」，M3 审核粒度）',
  `reviewer_id` BIGINT       NOT NULL COMMENT '审核人（追溯列，免外键）',
  `result`      VARCHAR(32)  NOT NULL COMMENT '结论字典（通过/退回；值域 V2 seed）',
  `comment`     VARCHAR(512) NULL COMMENT '审核意见（退回必填）',
  `annotations` JSON        NULL COMMENT '评审批注（图上标注 JSON 数组）',
  `created_at`  DATETIME(0)  NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '审核时间（UTC，服务端生成）',
  PRIMARY KEY (`id`),
  KEY `idx_asset_version` (`asset_id`, `version_id`),
  CONSTRAINT `fk_review_asset` FOREIGN KEY (`asset_id`) REFERENCES `asset` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `fk_review_version` FOREIGN KEY (`version_id`) REFERENCES `asset_version` (`id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='素材聚合·实体（M3 审核记录·业务轨）；只增不改，与 M6 审计日志双轨不可互替';

-- ---- TASK-022 fixture 追加（M5 表：asset_meta / thumbnail / asset_spec_report，V1 原文复制） ----

CREATE TABLE `asset_meta` (
  `id`         BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
  `version_id` BIGINT        NOT NULL COMMENT '所属版本，唯一（R16）',
  `meta_json`  JSON          NULL COMMENT '类型相关扩展元数据（键集随素材类型，外置字典）',
  `width`      INT           NULL COMMENT '冗余列（图像/视频宽，像素）',
  `height`     INT           NULL COMMENT '冗余列（图像/视频高，像素）',
  `duration`   DECIMAL(12,3) NULL COMMENT '冗余列（音视频时长，秒）',
  `created_at` DATETIME(0)   NOT NULL DEFAULT CURRENT_TIMESTAMP(0) COMMENT '落库时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_meta_version` (`version_id`),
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

-- ---- TASK-024 fixture 追加（游戏接入：game / api_key，V1 原文复制） ----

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

