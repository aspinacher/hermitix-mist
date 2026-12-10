package com.hermitix.domain.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * asset_tag 关系表访问（TASK-016；19 §四 V1 DDL：复合主键 (asset_id, tag_id)）。
 *
 * <p>M3 素材-标签多对多关系；本期只服务标签删除引用断言（countByTag），
 * 读写全量随 M3 素材编辑（TASK-017）落地。
 */
public interface AssetTagMapper {

    @Insert("""
            INSERT INTO `asset_tag` (asset_id, tag_id, created_at)
            VALUES (#{assetId}, #{tagId}, CURRENT_TIMESTAMP(0))
            """)
    int insert(@Param("assetId") long assetId, @Param("tagId") long tagId);

    @Select("SELECT COUNT(*) FROM `asset_tag` WHERE tag_id = #{tagId}")
    int countByTag(@Param("tagId") long tagId);

    @Select("SELECT tag_id FROM `asset_tag` WHERE asset_id = #{assetId}")
    List<Long> selectTagIdsByAsset(@Param("assetId") long assetId);

    @Delete("DELETE FROM `asset_tag` WHERE asset_id = #{assetId} AND tag_id = #{tagId}")
    int deleteByAssetAndTag(@Param("assetId") long assetId, @Param("tagId") long tagId);

    /** TASK-023：素材标签全清（彻底删除路径）。 */
    @Delete("DELETE FROM `asset_tag` WHERE asset_id = #{assetId}")
    int deleteByAsset(@Param("assetId") long assetId);
}