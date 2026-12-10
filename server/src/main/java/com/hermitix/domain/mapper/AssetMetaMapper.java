package com.hermitix.domain.mapper;

import com.hermitix.domain.model.AssetMeta;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * asset_meta 表访问（TASK-022；19 §4.13 V1 DDL：version_id 唯一）。
 */
public interface AssetMetaMapper {

    @Insert("""
            INSERT INTO `asset_meta` (version_id, meta_json, width, height, duration, created_at)
            VALUES (#{versionId}, #{metaJson}, #{width}, #{height}, #{duration}, CURRENT_TIMESTAMP(0))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(AssetMeta meta);

    @Select("SELECT * FROM `asset_meta` WHERE version_id = #{versionId}")
    AssetMeta selectByVersion(@Param("versionId") long versionId);

    /** TASK-023：彻底删除版本元数据。 */
    @org.apache.ibatis.annotations.Delete("DELETE FROM `asset_meta` WHERE version_id = #{versionId}")
    int deleteByVersion(@Param("versionId") long versionId);
}