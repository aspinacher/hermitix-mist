package com.hermitix.domain.mapper;

import com.hermitix.domain.model.AssetSpecReport;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * asset_spec_report 表访问（TASK-022；19 §4.18 V1 DDL：uk_version_rule 唯一，
 * idx_version_level 支撑「按版本含未解决拒绝档」查询）。
 */
public interface AssetSpecReportMapper {

    @Insert("""
            INSERT INTO `asset_spec_report` (version_id, rule_code, level, detail_json, resolved, created_at)
                        VALUES (#{versionId}, #{ruleCode}, #{level}, #{detailJson}, #{resolved}, CURRENT_TIMESTAMP(0))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(AssetSpecReport r);

    @Select("SELECT * FROM `asset_spec_report` WHERE version_id = #{versionId} ORDER BY id")
    List<AssetSpecReport> selectByVersion(@Param("versionId") long versionId);

    @org.apache.ibatis.annotations.Delete("DELETE FROM `asset_spec_report` WHERE version_id = #{versionId}")
    int deleteByVersion(@Param("versionId") long versionId);

    @Select("""
            SELECT COUNT(*) FROM `asset_spec_report`
            WHERE version_id = #{versionId} AND level = 'REJECTED' AND resolved = 0
            """)
    int countUnresolvedReject(@Param("versionId") long versionId);
}