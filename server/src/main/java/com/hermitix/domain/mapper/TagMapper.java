package com.hermitix.domain.mapper;

import com.hermitix.domain.model.Tag;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * tag 表访问（TASK-016；19 §四 V1 DDL 形状）。
 * uk_tag(project_id, name)——项目内唯一。
 */
public interface TagMapper {

    @Insert("""
            INSERT INTO `tag` (project_id, name, created_at)
            VALUES (#{projectId}, #{name}, CURRENT_TIMESTAMP(0))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(Tag tag);

    @Select("SELECT * FROM `tag` WHERE id = #{id}")
    Tag selectById(@Param("id") long id);

    @Select("SELECT * FROM `tag` WHERE project_id = #{projectId} ORDER BY id")
    List<Tag> selectByProject(@Param("projectId") long projectId);

    @Select("SELECT * FROM `tag` WHERE project_id = #{projectId} AND name = #{name}")
    Tag selectByName(@Param("projectId") long projectId, @Param("name") String name);

    @Delete("DELETE FROM `tag` WHERE id = #{id} AND project_id = #{projectId}")
    int deleteById(@Param("id") long id, @Param("projectId") long projectId);
}