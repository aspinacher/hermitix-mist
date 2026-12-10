package com.hermitix.domain.mapper;

import com.hermitix.domain.model.FileBlob;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * file_blob 表访问（TASK-018；19 §四 V1 DDL：uk_hash，ref_count 引用计数）。
 */
public interface FileBlobMapper {

    @Insert("""
            INSERT INTO `file_blob` (hash, object_key, size, ref_count, created_at)
            VALUES (#{hash}, #{objectKey}, #{size}, #{refCount}, CURRENT_TIMESTAMP(0))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(FileBlob blob);

    /** 秒传判定键：hash 全局唯一。 */
    @Select("SELECT * FROM `file_blob` WHERE hash = #{hash}")
    FileBlob selectByHash(@Param("hash") String hash);

    @Select("SELECT * FROM `file_blob` WHERE id = #{id}")
    FileBlob selectById(@Param("id") long id);

    @Update("UPDATE `file_blob` SET ref_count = ref_count + 1 WHERE id = #{id}")
    int incrementRef(@Param("id") long id);

    @Update("UPDATE `file_blob` SET ref_count = ref_count - 1 WHERE id = #{id} AND ref_count > 0")
    int decrementRef(@Param("id") long id);

    /** 归零且无引用（供回收任务物理删）。 */
    @Select("SELECT COUNT(*) FROM `asset_version` WHERE blob_id = #{id}")
    int countVersionRefs(@Param("id") long id);

    /** TASK-023：ref 归零且无版本引用时物理删记录（彻底删除路径）。 */
    @org.apache.ibatis.annotations.Delete("DELETE FROM `file_blob` WHERE id = #{id}")
    int deleteById(@Param("id") long id);
}