package com.hermitix.domain.mapper;

import com.hermitix.domain.model.ApiKey;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * api_key 表访问（TASK-024；19 §4.20 V1 DDL：uk_key_hash 唯一，A7 查询层双判定）。
 */
public interface ApiKeyMapper {

    @Insert("""
            INSERT INTO `api_key` (game_id, key_hash, key_prefix, status, expire_at, remark,
                                   created_by, created_at)
            VALUES (#{gameId}, #{keyHash}, #{keyPrefix}, #{status}, #{expireAt}, #{remark},
                    #{createdBy}, CURRENT_TIMESTAMP(0))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(ApiKey k);

    @Select("SELECT * FROM `api_key` WHERE key_hash = #{keyHash}")
    ApiKey selectByHash(@Param("keyHash") String keyHash);

    @Select("SELECT * FROM `api_key` WHERE id = #{id}")
    ApiKey selectById(@Param("id") long id);

    @Select("SELECT * FROM `api_key` WHERE game_id = #{gameId} ORDER BY id")
    List<ApiKey> selectByGame(@Param("gameId") long gameId);

    /** 吊销（即时生效：status=已吊销 + revoked_at）。 */
    @Update("""
            UPDATE `api_key` SET status = 'REVOKED', revoked_at = CURRENT_TIMESTAMP(0)
            WHERE id = #{id} AND status = 'ACTIVE'
            """)
    int revoke(@Param("id") long id);

    /** 轮换：旧密钥即时吊销 + 新密钥走 insert（21 A7）。 */
    @Update("""
            UPDATE `api_key` SET status = 'REVOKED', revoked_at = CURRENT_TIMESTAMP(0)
            WHERE id = #{id} AND status = 'ACTIVE'
            """)
    int revokeForRotate(@Param("id") long id);

    /** 最近使用回写（API 调用不写审计流水，以此收敛使用痕迹）。 */
    @Update("UPDATE `api_key` SET last_used_at = CURRENT_TIMESTAMP(0), last_used_ip = #{ip} WHERE id = #{id}")
    int touchUsage(@Param("id") long id, @Param("ip") String ip);
}