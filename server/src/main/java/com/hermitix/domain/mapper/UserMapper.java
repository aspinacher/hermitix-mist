package com.hermitix.domain.mapper;

import com.hermitix.domain.model.User;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * user 表最小 CRUD（TASK-009，登录链路 M1）。
 *
 * <p>注解式 mapper（M0 无动态 SQL 需求；复杂检索 XML 化随 M3 展开）。
 * 登录失败计数持久化对应 19 §4.1 login_fail_count/login_locked_until（TC-0009 重启不绕过）。
 */
public interface UserMapper {

    @Insert("""
            INSERT INTO `user` (username, password_hash, display_name, global_role, status,
                                login_fail_count, created_at, updated_at)
            VALUES (#{username}, #{passwordHash}, #{displayName}, #{globalRole}, #{status},
                    0, CURRENT_TIMESTAMP(0), CURRENT_TIMESTAMP(0))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(User user);

    @Select("SELECT * FROM `user` WHERE id = #{id}")
    User selectById(@Param("id") long id);

    @Select("SELECT * FROM `user` WHERE username = #{username}")
    User selectByUsername(@Param("username") String username);

    @Update("""
            UPDATE `user` SET login_fail_count = #{loginFailCount},
                          login_locked_until = #{loginLockedUntil},
                          updated_at = CURRENT_TIMESTAMP(0)
            WHERE id = #{id}
            """)
    int updateLoginFailure(@Param("id") long id,
                          @Param("loginFailCount") int loginFailCount,
                          @Param("loginLockedUntil") java.time.LocalDateTime loginLockedUntil);

    @Update("UPDATE `user` SET status = #{status}, updated_at = CURRENT_TIMESTAMP(0) WHERE id = #{id}")
    int updateStatus(@Param("id") long id, @Param("status") String status);

    @Update("UPDATE `user` SET password_hash = #{passwordHash}, updated_at = CURRENT_TIMESTAMP(0) WHERE id = #{id}")
    int updatePasswordHash(@Param("id") long id, @Param("passwordHash") String passwordHash);

    @Update("UPDATE `user` SET last_login_at = CURRENT_TIMESTAMP(0), updated_at = CURRENT_TIMESTAMP(0) WHERE id = #{id}")
    int updateLastLogin(@Param("id") long id);

    @Delete("DELETE FROM `user` WHERE id = #{id}")
    int deleteById(@Param("id") long id);

    /** TASK-023：账户列表分页（admin users；status 可空筛）。 */
    @Select("""
            <script>
            SELECT * FROM `user`
            <where>
                <if test="status != null">AND status = #{status}</if>
            </where>
            ORDER BY id LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    java.util.List<User> selectPage(@Param("status") String status,
                                    @Param("limit") int limit, @Param("offset") int offset);

    @Select("""
            <script>
            SELECT COUNT(*) FROM `user`
            <where>
                <if test="status != null">AND status = #{status}</if>
            </where>
            </script>
            """)
    long countAll(@Param("status") String status);

    /** TASK-023：账户编辑（display_name/status；密码走 updatePasswordHash）。 */
    @Update("""
            UPDATE `user` SET display_name = #{displayName},
            status = #{status}, updated_at = CURRENT_TIMESTAMP(0)
            WHERE id = #{id}
            """)
    int updateProfile(@Param("id") long id, @Param("displayName") String displayName,
                      @Param("status") String status);
}