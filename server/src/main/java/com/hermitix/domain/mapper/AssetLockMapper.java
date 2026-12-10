package com.hermitix.domain.mapper;

import com.hermitix.domain.model.AssetLock;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * asset_lock 表访问（TASK-017 Delete 断言 + TASK-019 锁端点；19 §四 V1 DDL）。
 *
 * <p>有效锁判定：expire_at > NOW(0)（V1 注释：查询层视为有效，过期行由定时任务物理清理）。
 */
public interface AssetLockMapper {

    /** 查询素材的有效锁（无有效锁返回 null）。 */
    @Select("SELECT * FROM `asset_lock` WHERE asset_id = #{assetId} AND expire_at > NOW(0)")
    AssetLock selectValidLock(@Param("assetId") long assetId);

    @Select("SELECT * FROM `asset_lock` WHERE asset_id = #{assetId}")
    AssetLock selectAnyLock(@Param("assetId") long assetId);

    @org.apache.ibatis.annotations.Insert("""
            INSERT INTO `asset_lock` (asset_id, locked_by, expire_at, created_at)
            VALUES (#{assetId}, #{lockedBy}, #{expireAt}, CURRENT_TIMESTAMP(0))
            """)
    int insert(com.hermitix.domain.model.AssetLock lock);

    @org.apache.ibatis.annotations.Delete("DELETE FROM `asset_lock` WHERE asset_id = #{assetId}")
    int deleteByAsset(@org.apache.ibatis.annotations.Param("assetId") long assetId);

    /** TASK-019：续锁（同一持有人刷新过期时刻；A4 过期锁可覆盖的场景由服务层先删后插）。 */
    @org.apache.ibatis.annotations.Update("UPDATE `asset_lock` SET expire_at = #{expireAt} WHERE asset_id = #{assetId}")
    int updateExpire(@org.apache.ibatis.annotations.Param("assetId") long assetId,
                     @org.apache.ibatis.annotations.Param("expireAt") java.time.LocalDateTime expireAt);
}
