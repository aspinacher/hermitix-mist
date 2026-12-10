package com.hermitix.domain.mapper;

import com.hermitix.domain.model.AssetReview;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * asset_review 表访问（TASK-020；19 §四 V1 DDL：业务轨只增不改）。
 *
 * <p>pending 队列按项目范围过滤：projectIds 为空 = 系统管理员全局视图；
 * 非空 = 项目管理员可见的这些项目的待审版本。
 */
public interface AssetReviewMapper {

    @Insert("""
            INSERT INTO `asset_review` (asset_id, version_id, reviewer_id, result, comment, annotations, created_at)
            VALUES (#{assetId}, #{versionId}, #{reviewerId}, #{result}, #{comment}, #{annotations}, CURRENT_TIMESTAMP(0))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(AssetReview review);

    @Select("SELECT * FROM `asset_review` WHERE asset_id = #{assetId} ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}")
    List<AssetReview> selectPageByAsset(@Param("assetId") long assetId,
                                       @Param("limit") int limit, @Param("offset") int offset);

    @Select("SELECT COUNT(*) FROM `asset_review` WHERE asset_id = #{assetId}")
    long countByAsset(@Param("assetId") long assetId);

    @Select("""
            <script>
            SELECT v.*, a.name AS asset_name, a.project_id AS project_id
            FROM `asset_version` v JOIN `asset` a ON v.asset_id = a.id
            WHERE v.status = 'PENDING'
            <if test="projectIds != null and projectIds.size() > 0">
                AND a.project_id IN
                <foreach collection="projectIds" item="pid" open="(" separator="," close=")">#{pid}</foreach>
            </if>
            ORDER BY v.id DESC LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<com.hermitix.domain.model.AssetVersion> selectPendingPage(
            @Param("projectIds") List<Long> projectIds,
            @Param("limit") int limit, @Param("offset") int offset);

    @Select("""
            <script>
            SELECT COUNT(*)
            FROM `asset_version` v JOIN `asset` a ON v.asset_id = a.id
            WHERE v.status = 'PENDING'
            <if test="projectIds != null and projectIds.size() > 0">
                AND a.project_id IN
                <foreach collection="projectIds" item="pid" open="(" separator="," close=")">#{pid}</foreach>
            </if>
            </script>
            """)
    long countPending(@Param("projectIds") List<Long> projectIds);
}