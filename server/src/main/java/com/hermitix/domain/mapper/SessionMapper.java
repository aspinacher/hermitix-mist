package com.hermitix.domain.mapper;

import com.hermitix.domain.model.Session;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * session 表最小 CRUD（TASK-009，登录链路 M1）。
 *
 * <p>R1 口径：用户禁用→会话物理 DELETE（19 §三 R1）；Token 单点失效=按 id+user 删（T11）。
 * 令牌为不透明随机串（64 hex），uk_token 兜底并发重名。
 */
public interface SessionMapper {

    @Insert("""
            INSERT INTO `session` (token, user_id, expire_at, client_info, created_at)
            VALUES (#{token}, #{userId}, #{expireAt}, #{clientInfo}, CURRENT_TIMESTAMP(0))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(Session session);

    @Select("SELECT * FROM `session` WHERE token = #{token}")
    Session selectByToken(@Param("token") String token);

    @Select("SELECT * FROM `session` WHERE id = #{id}")
    Session selectById(@Param("id") long id);

    @Delete("DELETE FROM `session` WHERE id = #{id} AND user_id = #{userId}")
    int deleteByIdAndUser(@Param("id") long id, @Param("userId") long userId);

    @Delete("DELETE FROM `session` WHERE user_id = #{userId}")
    int deleteByUser(@Param("userId") long userId);

    @Update("UPDATE `session` SET expire_at = #{expireAt} WHERE id = #{id}")
    int updateExpireAt(@Param("id") long id,
                     @Param("expireAt") java.time.LocalDateTime expireAt);

    @Delete("DELETE FROM `session` WHERE user_id = #{userId} AND id <> #{keepId}")
    int deleteOthersByUser(@Param("userId") long userId, @Param("keepId") long keepId);

    @Select("SELECT * FROM `session` WHERE user_id = #{userId}")
    java.util.List<Session> selectAllByUser(@Param("userId") long userId);

    @Delete("DELETE FROM `session` WHERE expire_at < NOW(0)")
    int deleteExpired();
}