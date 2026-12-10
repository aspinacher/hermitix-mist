package com.hermitix.domain.mapper;

import com.hermitix.domain.model.Thumbnail;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * thumbnail 表访问（TASK-022；19 §4.14 V1 DDL：uk_thumbnail=(blob_hash, spec)，
 * 重复生成即覆盖语义——先删后插）。
 */
public interface ThumbnailMapper {

    @Select("SELECT * FROM `thumbnail` WHERE blob_hash = #{blobHash} AND spec = #{spec}")
    Thumbnail selectByHashSpec(@Param("blobHash") String blobHash,
                               @Param("spec") String spec);

    @Delete("DELETE FROM `thumbnail` WHERE blob_hash = #{blobHash} AND spec = #{spec}")
    int deleteByHashSpec(@Param("blobHash") String blobHash, @Param("spec") String spec);

    @Insert("""
            INSERT INTO `thumbnail` (blob_hash, spec, object_key, created_at)
            VALUES (#{blobHash}, #{spec}, #{objectKey}, CURRENT_TIMESTAMP(0))
            """)
    int insert(Thumbnail t);
}