package com.hermitix.domain.mapper;

import com.hermitix.domain.model.Game;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * game 表访问（TASK-024；19 §4.19 V1 DDL：uk_game_code/uk_game_project 双唯一）。
 */
public interface GameMapper {

    @Insert("""
            INSERT INTO `game` (game_code, name, project_id, status, remark, created_by, created_at)
            VALUES (#{gameCode}, #{name}, #{projectId}, #{status}, #{remark}, #{createdBy}, CURRENT_TIMESTAMP(0))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(Game g);

    @Select("SELECT * FROM `game` WHERE id = #{id}")
    Game selectById(@Param("id") long id);

    @Select("SELECT * FROM `game` WHERE game_code = #{gameCode}")
    Game selectByCode(@Param("gameCode") String gameCode);

    @Select("SELECT * FROM `game` WHERE project_id = #{projectId}")
    Game selectByProject(@Param("projectId") long projectId);

    @Select("SELECT * FROM `game` ORDER BY id")
    List<Game> selectAll();
}