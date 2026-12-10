package com.hermitix.domain.mapper;

import com.hermitix.domain.model.SystemConfig;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * system_config 表访问（TASK-023；19 §4.16 V1 DDL：key 主键）。
 */
public interface SystemConfigMapper {

    @Select("SELECT * FROM `system_config` WHERE `key` = #{key}")
    SystemConfig selectByKey(@Param("key") String key);

    @Select("SELECT * FROM `system_config` ORDER BY `key`")
    List<SystemConfig> selectAll();

    /** 标量值直取（VersionService 分发地址/校验和读取；value 为 H2 保留字须反引号）。 */
    @Select("SELECT `value` FROM `system_config` WHERE `key` = #{key}")
    String selectValue(@Param("key") String key);

    /** TASK-023：配置键删除（回滚恢复出厂语义，OpsService 用）。 */
    @org.apache.ibatis.annotations.Delete("DELETE FROM `system_config` WHERE `key` = #{key}")
    int deleteByKey(@Param("key") String key);

    @Insert("""
            INSERT INTO `system_config` (`key`, `value`, description, updated_by, updated_at)
            VALUES (#{key}, #{value}, #{description}, #{updatedBy}, CURRENT_TIMESTAMP(0))
            """)
    int insert(SystemConfig c);

    @Update("""
            UPDATE `system_config` SET `value` = #{value}, updated_by = #{updatedBy},
            updated_at = CURRENT_TIMESTAMP(0) WHERE `key` = #{key}
            """)
    int update(SystemConfig c);
}