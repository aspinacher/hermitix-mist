package com.hermitix.domain.mapper;

import com.hermitix.domain.model.Category;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * category 表访问（TASK-016；19 §四 V1 DDL 形状）。
 *
 * <p>uk_category(project_id, parent_id, name)：非空父目录同名由 DB 拒（3004）；
 * NULL 父（根目录）MySQL 不去重 → selectRootByName 供应用层断言。
 */
public interface CategoryMapper {

    @Insert("""
            INSERT INTO `category` (project_id, parent_id, name, created_by, created_at)
            VALUES (#{projectId}, #{parentId}, #{name}, #{createdBy}, CURRENT_TIMESTAMP(0))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(Category category);

    @Select("SELECT * FROM `category` WHERE id = #{id}")
    Category selectById(@Param("id") long id);

    @Select("SELECT * FROM `category` WHERE project_id = #{projectId} ORDER BY id")
    List<Category> selectByProject(@Param("projectId") long projectId);

    /** 应用层断言：根目录（parent_id IS NULL）同名预检（MySQL NULL 不去重的补偿）。 */
    @Select("SELECT * FROM `category` WHERE project_id = #{projectId} AND parent_id IS NULL AND name = #{name}")
    Category selectRootByName(@Param("projectId") long projectId, @Param("name") String name);

    /** 同父同名预检（parent_id 非空；DB uk 之外的友好 3004 前置）。 */
    @Select("SELECT * FROM `category` WHERE project_id = #{projectId} AND parent_id = #{parentId} AND name = #{name}")
    Category selectByParentAndName(@Param("projectId") long projectId, @Param("parentId") long parentId,
                                 @Param("name") String name);

    @Select("SELECT COUNT(*) FROM `category` WHERE parent_id = #{parentId}")
    int countChildren(@Param("parentId") long parentId);

    @Update("""
            UPDATE `category` SET parent_id = #{parentId}, name = #{name}
            WHERE id = #{id} AND project_id = #{projectId}
            """)
    int updateParentAndName(@Param("id") long id, @Param("projectId") long projectId,
                           @Param("parentId") Long parentId, @Param("name") String name);

    @Delete("DELETE FROM `category` WHERE id = #{id} AND project_id = #{projectId}")
    int deleteById(@Param("id") long id, @Param("projectId") long projectId);
}