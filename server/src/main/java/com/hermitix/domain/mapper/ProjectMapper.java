package com.hermitix.domain.mapper;

import com.hermitix.domain.model.Project;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * project 表最小 CRUD（TASK-009 五域之一，M2）。
 * name 全局唯一（uk_name，M2 口径）；归档=status 翻转（T12，不物理删）。
 * TASK-015 增补：设置更新/分页列表/我的项目集合查询（成员轨→项目表）。
 */
public interface ProjectMapper {

    @Insert("""
            INSERT INTO `project` (name, description, status, guest_download_enabled, created_by, created_at, updated_at)
            VALUES (#{name}, #{description}, #{status}, #{guestDownloadEnabled}, #{createdBy},
                    CURRENT_TIMESTAMP(0), CURRENT_TIMESTAMP(0))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(Project project);

    @Select("SELECT * FROM `project` WHERE id = #{id}")
    Project selectById(@Param("id") long id);

    @Select("SELECT * FROM `project` WHERE name = #{name}")
    Project selectByName(@Param("name") String name);

    @Update("UPDATE `project` SET status = #{status}, archived_at = CURRENT_TIMESTAMP(0), updated_at = CURRENT_TIMESTAMP(0) WHERE id = #{id}")
    int markArchived(@Param("id") long id, @Param("status") String status);

    @Delete("DELETE FROM `project` WHERE id = #{id}")
    int deleteById(@Param("id") long id);

    /** TASK-015：设置更新（名称/描述/访客下载开关；uk_name 冲突由 DB 约束兜底→3004）。 */
    @Update("""
            UPDATE `project` SET name = #{name}, description = #{description},
                  guest_download_enabled = #{guestDownloadEnabled}, updated_at = CURRENT_TIMESTAMP(0)
            WHERE id = #{id}
            """)
    int updateSettings(Project project);

    /** TASK-015：全量列表（系统管理员视图；分页由调用方 limit/offset 传入）。 */
    @Select("SELECT * FROM `project` ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}")
    List<Project> selectPage(@Param("limit") int limit, @Param("offset") int offset);

    @Select("SELECT COUNT(*) FROM `project`")
    int countAll();

    /** TASK-015：按 id 集合查（我的项目视图：成员表→项目表）。 */
    @Select("""
            <script>
            SELECT * FROM `project` WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            ORDER BY id DESC
            </script>
            """)
    List<Project> selectByIds(@Param("ids") List<Long> ids);
}