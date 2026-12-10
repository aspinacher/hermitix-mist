package com.hermitix.domain.mapper;

import com.hermitix.domain.model.UploadTask;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * upload_task 表访问（TASK-018；19 §四 V1 DDL：uk_sha_user）。
 * 位图更新幂等按位 OR（重传安全，V1 表注释）。
 */
public interface UploadTaskMapper {

    @Insert("""
            INSERT INTO `upload_task` (sha256, project_id, category_id, name, user_id, size,
                                    total_chunks, chunk_bitmap, status, expire_at, created_at)
            VALUES (#{sha256}, #{projectId}, #{categoryId}, #{name}, #{userId}, #{size},
                    #{totalChunks}, #{chunkBitmap}, #{status}, #{expireAt}, CURRENT_TIMESTAMP(0))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(UploadTask task);

    @Select("SELECT * FROM `upload_task` WHERE id = #{id}")
    UploadTask selectById(@Param("id") long id);

    /** 续传锚点：同一用户同一文件的任务（uk_sha_user）。 */
    @Select("SELECT * FROM `upload_task` WHERE sha256 = #{sha256} AND user_id = #{userId}")
    UploadTask selectByShaAndUser(@Param("sha256") String sha256, @Param("userId") long userId);

    /** 行锁读取（位图读-改-写在事务内完成，避免并发丢位）。 */
    @Select("SELECT * FROM `upload_task` WHERE id = #{id} FOR UPDATE")
    UploadTask selectByIdForUpdate(@Param("id") long id);

    /** 位图全量写回（Java 侧按位 OR 后的值；MySQL/H2 通用）。 */
    @Update("UPDATE `upload_task` SET chunk_bitmap = #{chunkBitmap} WHERE id = #{id}")
    int updateBitmap(@Param("id") long id, @Param("chunkBitmap") byte[] chunkBitmap);
    @Update("UPDATE `upload_task` SET status = #{status} WHERE id = #{id}")
    int updateStatus(@Param("id") long id, @Param("status") String status);
}