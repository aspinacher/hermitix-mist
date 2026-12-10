package com.hermitix.domain.mapper;

import com.hermitix.domain.model.ProjectMember;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * project_member 表访问（TASK-015；19 §四 V1 DDL 形状）。
 *
 * <p>复合主键（project_id, user_id）无自增 id；角色列 project_role；
 * countAdmins=「项目至少一名有效管理员」判据（移除/降级前置校验）。
 */
public interface ProjectMemberMapper {

    @Insert("""
            INSERT INTO `project_member` (project_id, user_id, project_role, created_by, created_at)
            VALUES (#{projectId}, #{userId}, #{projectRole}, #{createdBy}, CURRENT_TIMESTAMP(0))
            """)
    int insert(ProjectMember member);

    @Select("SELECT * FROM `project_member` WHERE project_id = #{projectId} ORDER BY created_at")
    List<ProjectMember> selectByProject(@Param("projectId") long projectId);

    @Select("SELECT * FROM `project_member` WHERE user_id = #{userId} ORDER BY created_at")
    List<ProjectMember> selectByUser(@Param("userId") long userId);

    @Select("SELECT * FROM `project_member` WHERE project_id = #{projectId} AND user_id = #{userId}")
    ProjectMember selectByProjectAndUser(@Param("projectId") long projectId, @Param("userId") long userId);

    @Select("SELECT COUNT(*) FROM `project_member` WHERE project_id = #{projectId} AND project_role = 'PROJECT_ADMIN'")
    int countAdmins(@Param("projectId") long projectId);

    @Update("""
            UPDATE `project_member` SET project_role = #{projectRole}
            WHERE project_id = #{projectId} AND user_id = #{userId}
            """)
    int updateRole(@Param("projectId") long projectId, @Param("userId") long userId,
                  @Param("projectRole") String projectRole);

    @Delete("DELETE FROM `project_member` WHERE project_id = #{projectId} AND user_id = #{userId}")
    int deleteByProjectAndUser(@Param("projectId") long projectId, @Param("userId") long userId);

    /** TASK-020：用户担任项目管理员的项目 id 集合（待审队列范围）。 */
    @Select("SELECT project_id FROM `project_member` WHERE user_id = #{userId} AND project_role = 'PROJECT_ADMIN'")
    List<Long> selectAdminProjectIds(@Param("userId") long userId);
}