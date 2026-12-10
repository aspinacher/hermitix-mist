-- ============================================================================
-- V2__seed_dict.sql — dict 字典表种子（值域契约，反硬编码 R4 / 01 §11.4 / 19 §4.21）
-- 口径：码值英文大写约定（与 M2 project_role=ADMIN/MEMBER/GUEST 一致）；label 中文外置；
--       子类以 parent_code 挂大类；新增类型走管理端扩展（M6 F6.4），不发版。
-- 来源：07 §2 素材分类总表（12 大类+子类）；M1~M6 状态/角色/动作字典；19 §四 各表注释。
-- ============================================================================

INSERT INTO `dict` (`dict_type`, `dict_code`, `label`, `parent_code`, `sort_no`, `extra_json`, `enabled`) VALUES
-- asset_type：12 大类（07 §2/§3 结论 1）
('asset_type', 'ART2D', '2D 美术', NULL, 1, '{"formats": "png jpg jpeg tga bmp webp exr", "preview": "缩略图+大图 P0"}', 1),
('asset_type', 'ANIM', '动画', NULL, 2, '{"formats": "Spine/DragonBones/Live2D/Lottie", "preview": "通用图标 P0"}', 1),
('asset_type', 'MODEL3D', '三维', NULL, 3, '{"formats": "fbx obj gltf glb blend dae usdz", "preview": "通用图标 P0"}', 1),
('asset_type', 'AUDIO', '音频', NULL, 4, '{"formats": "wav ogg mp3 aiff flac m4a", "preview": "试听播放 P0"}', 1),
('asset_type', 'VIDEO', '视频', NULL, 5, '{"formats": "mp4 mov webm avi", "preview": "通用图标 P0"}', 1),
('asset_type', 'DATA', '配置数据', NULL, 6, '{"formats": "xlsx csv json xml yaml lua txt tsv", "preview": "文本预览 P0"}', 1),
('asset_type', 'UI', '界面', NULL, 7, '{"formats": "svg png figma sketch", "preview": "按位图处理"}', 1),
('asset_type', 'FONT', '字体', NULL, 8, '{"formats": "ttf otf woff woff2", "preview": "字体名显示 P1"}', 1),
('asset_type', 'DOC', '文档', NULL, 9, '{"formats": "md docx pdf pptx", "preview": "md/txt 预览 P0"}', 1),
('asset_type', 'VFX', '特效', NULL, 10, '{"formats": "prefab tres asset vfx shader glsl hlsl mat", "preview": "通用图标 P0"}', 1),
('asset_type', 'THIRD_PARTY', '第三方资源', NULL, 11, '{"formats": "unitypackage zip rar 7z + LICENSE", "preview": "通用图标 P0"}', 1),
('asset_type', 'OTHER', '其他', NULL, 12, '{"formats": "*", "preview": "通用图标 P0（兜底大类）"}', 1),
-- asset_type：子类（07 §2 总表，v1.1 扩 Lottie/位图字体）
('asset_type', 'BITMAP_TEXTURE', '位图/纹理', 'ART2D', 1, NULL, 1),
('asset_type', 'SOURCE_FILE', '源文件', 'ART2D', 2, NULL, 1),
('asset_type', 'FRAME_SEQUENCE', '序列帧', 'ART2D', 3, NULL, 1),
('asset_type', 'SKELETON', '骨骼动画', 'ANIM', 1, NULL, 1),
('asset_type', 'LIVE2D', 'Live2D', 'ANIM', 2, NULL, 1),
('asset_type', 'LOTTIE', 'Lottie 动效', 'ANIM', 3, NULL, 1),
('asset_type', 'MODEL', '模型', 'MODEL3D', 1, NULL, 1),
('asset_type', 'MATERIAL_TEXTURE', '材质/贴图', 'MODEL3D', 2, NULL, 1),
('asset_type', 'AUDIO_CLIP', '音效/BGM/语音', 'AUDIO', 1, NULL, 1),
('asset_type', 'VIDEO_CLIP', '演示/过场', 'VIDEO', 1, NULL, 1),
('asset_type', 'DESIGN_TABLE', '策划表/数值', 'DATA', 1, NULL, 1),
('asset_type', 'UI_ASSET', 'UI 源文件/切图', 'UI', 1, NULL, 1),
('asset_type', 'FONT_FILE', '字体文件', 'FONT', 1, NULL, 1),
('asset_type', 'BITMAP_FONT', '位图字体', 'FONT', 2, NULL, 1),
('asset_type', 'DOC_FILE', '说明/规范', 'DOC', 1, NULL, 1),
('asset_type', 'VFX_ASSET', '粒子/材质/着色器', 'VFX', 1, NULL, 1),
('asset_type', 'THIRD_PARTY_PACK', '商店资产/插件/SDK/授权', 'THIRD_PARTY', 1, NULL, 1),
('asset_type', 'ANY_FILE', '任意文件', 'OTHER', 1, NULL, 1);

INSERT INTO `dict` (`dict_type`, `dict_code`, `label`, `parent_code`, `sort_no`, `extra_json`, `enabled`) VALUES
-- global_role：全局角色（19 §4.1：系统管理员为唯一全局特权值）
('global_role', 'SYS_ADMIN', '系统管理员', NULL, 1, NULL, 1),
('global_role', 'USER', '普通用户', NULL, 2, NULL, 1);

INSERT INTO `dict` (`dict_type`, `dict_code`, `label`, `parent_code`, `sort_no`, `extra_json`, `enabled`) VALUES
-- project_role：项目内角色（M1 §1 四级角色之项目三级；码值与 M2 project_role 一致）
('project_role', 'ADMIN', '项目管理员', NULL, 1, NULL, 1),
('project_role', 'MEMBER', '成员', NULL, 2, NULL, 1),
('project_role', 'GUEST', '访客', NULL, 3, NULL, 1);

INSERT INTO `dict` (`dict_type`, `dict_code`, `label`, `parent_code`, `sort_no`, `extra_json`, `enabled`) VALUES
-- user_status / project_status
('user_status', 'ACTIVE', '活跃', NULL, 1, NULL, 1),
('user_status', 'DISABLED', '禁用', NULL, 2, NULL, 1),
('project_status', 'ACTIVE', '活跃', NULL, 1, NULL, 1),
('project_status', 'ARCHIVED', '归档', NULL, 2, NULL, 1);

INSERT INTO `dict` (`dict_type`, `dict_code`, `label`, `parent_code`, `sort_no`, `extra_json`, `enabled`) VALUES
-- asset_status：素材状态字典（19 §4.8：软删除不释放名称）
('asset_status', 'PENDING', '待审', NULL, 1, NULL, 1),
('asset_status', 'NORMAL', '正常', NULL, 2, NULL, 1),
('asset_status', 'DRAFT', '草稿', NULL, 3, NULL, 1),
('asset_status', 'DELETED', '已删除（回收站）', NULL, 4, NULL, 1),
('asset_status', 'DESTROYED', '已销毁', NULL, 5, NULL, 1);

INSERT INTO `dict` (`dict_type`, `dict_code`, `label`, `parent_code`, `sort_no`, `extra_json`, `enabled`) VALUES
-- asset_version_status / change_type / upload_task_status
('asset_version_status', 'PENDING', '待审', NULL, 1, NULL, 1),
('asset_version_status', 'APPROVED', '通过', NULL, 2, NULL, 1),
('asset_version_status', 'REJECTED', '退回', NULL, 3, NULL, 1),
('asset_version_change_type', 'CREATE', '新建', NULL, 1, NULL, 1),
('asset_version_change_type', 'UPDATE', '更新', NULL, 2, NULL, 1),
('asset_version_change_type', 'ROLLBACK', '回滚', NULL, 3, NULL, 1),
('upload_task_status', 'UPLOADING', '上传中', NULL, 1, NULL, 1),
('upload_task_status', 'COMPLETED', '已完成', NULL, 2, NULL, 1),
('upload_task_status', 'EXPIRED', '已过期', NULL, 3, NULL, 1);

INSERT INTO `dict` (`dict_type`, `dict_code`, `label`, `parent_code`, `sort_no`, `extra_json`, `enabled`) VALUES
-- game_status / api_key_status（两套状态字典：游戏=启用/停用，密钥=启用/已吊销；R53 口径）
('game_status', 'ACTIVE', '启用', NULL, 1, NULL, 1),
('game_status', 'SUSPENDED', '停用', NULL, 2, NULL, 1),
('api_key_status', 'ACTIVE', '启用', NULL, 1, NULL, 1),
('api_key_status', 'REVOKED', '已吊销', NULL, 2, NULL, 1);

INSERT INTO `dict` (`dict_type`, `dict_code`, `label`, `parent_code`, `sort_no`, `extra_json`, `enabled`) VALUES
-- asset_review_result / asset_spec_report_level
('asset_review_result', 'APPROVED', '通过', NULL, 1, NULL, 1),
('asset_review_result', 'REJECTED', '退回', NULL, 2, NULL, 1),
('asset_spec_report_level', 'PASS', '通过', NULL, 1, NULL, 1),
('asset_spec_report_level', 'WARN', '警告', NULL, 2, NULL, 1),
('asset_spec_report_level', 'REJECT', '拒绝', NULL, 3, NULL, 1);

INSERT INTO `dict` (`dict_type`, `dict_code`, `label`, `parent_code`, `sort_no`, `extra_json`, `enabled`) VALUES
-- audit_action：审计动作类型（M6 必记七类+登出/配置变更；值域以 V2 为契约）
('audit_action', 'LOGIN', '登录', NULL, 1, NULL, 1),
('audit_action', 'LOGOUT', '登出', NULL, 2, NULL, 1),
('audit_action', 'UPLOAD', '上传', NULL, 3, NULL, 1),
('audit_action', 'DOWNLOAD', '下载', NULL, 4, NULL, 1),
('audit_action', 'DELETE', '删除', NULL, 5, NULL, 1),
('audit_action', 'LOCK', '锁定', NULL, 6, NULL, 1),
('audit_action', 'UNLOCK', '解锁', NULL, 7, NULL, 1),
('audit_action', 'REVIEW', '审核', NULL, 8, NULL, 1),
('audit_action', 'CONFIG_CHANGE', '配置变更', NULL, 9, NULL, 1);

INSERT INTO `dict` (`dict_type`, `dict_code`, `label`, `parent_code`, `sort_no`, `extra_json`, `enabled`) VALUES
-- license_source / license_type（M3 v1.1 授权登记：来源三类必填登记项）
('license_source', 'THIRD_PARTY', '第三方资源', NULL, 1, NULL, 1),
('license_source', 'FONT', '字体', NULL, 2, NULL, 1),
('license_source', 'PURCHASED_AUDIO', '外购音频', NULL, 3, NULL, 1),
('license_type', 'OWN', '自有', NULL, 1, NULL, 1),
('license_type', 'PURCHASED', '外购', NULL, 2, NULL, 1),
('license_type', 'OPEN_SOURCE', '开源', NULL, 3, NULL, 1),
('license_type', 'OUTSOURCE', '外包', NULL, 4, NULL, 1);

INSERT INTO `dict` (`dict_type`, `dict_code`, `label`, `parent_code`, `sort_no`, `extra_json`, `enabled`) VALUES
-- target_type（audit_log 对象类型）/ thumbnail_spec（缩略图规格两档）
('target_type', 'ASSET', '素材', NULL, 1, NULL, 1),
('target_type', 'VERSION', '版本', NULL, 2, NULL, 1),
('target_type', 'PROJECT', '项目', NULL, 3, NULL, 1),
('target_type', 'USER', '用户', NULL, 4, NULL, 1),
('target_type', 'CONFIG', '配置', NULL, 5, NULL, 1),
('target_type', 'GAME', '游戏', NULL, 6, NULL, 1),
('target_type', 'API_KEY', '密钥', NULL, 7, NULL, 1),
('thumbnail_spec', 'PREVIEW', '预览档', NULL, 1, NULL, 1),
('thumbnail_spec', 'GRID', '网格档', NULL, 2, NULL, 1);
