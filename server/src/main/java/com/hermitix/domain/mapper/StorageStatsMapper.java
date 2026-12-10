package com.hermitix.domain.mapper;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/**
 * 存储统计聚合查询（M6 F6.3；20 §5.1 GET /api/v1/admin/stats）。
 *
 * <p><b>口径</b>（需求文档系统管理模块 S3 + 端侧详设 §3.9 存储统计行）：
 * <ul>
 *   <li><b>逻辑总量</b> = SUM(asset_version.size)——按版本累计（同一素材多版本各计一份）；</li>
 *   <li><b>物理占用</b> = SUM(file_blob.size)——file_blob 按内容寻址去重（hash 唯一），
 *       故为 RustFS 侧实际对象占用；</li>
 *   <li><b>去重节省量</b> = 逻辑总量 − 物理占用（M6 S3 定稿口径，不可为负——物理不应大于逻辑）；</li>
 *   <li><b>项目占用 Top</b> = 按 project_id 分组求和；</li>
 *   <li><b>类型分布</b> = 按 asset.type 分组计数与字节和。</li>
 * </ul>
 *
 * <p><b>为何物理占用走 DB 侧</b>：RustFS 侧无 bucket 用量/list API（BlobStore 只有单对象
 * statSize），逐对象 stat 求和既慢又无法覆盖孤儿 blob；file_blob 表是对象账本，其
 * size 求和即去重后物理占用的权威口径。
 *
 * <p><b>隔离</b>：所有查询强制带 project_id（F2.4 隔离原则）——projectId 为 null 时
 * 走系统管理员全局视图，否则仅该项目。
 */
public interface StorageStatsMapper {

    /** 逻辑总量（按版本累计）。 */
    @Select("""
            <script>
            SELECT COALESCE(SUM(v.size), 0) FROM `asset_version` v
            JOIN `asset` a ON a.id = v.asset_id
            <where>
              <if test="projectId != null">AND a.project_id = #{projectId}</if>
            </where>
            </script>
            """)
    long logicalTotalBytes(@Param("projectId") Long projectId);

    /** 物理占用（file_blob 去重后对象字节和；按项目过滤经 asset_version→asset 关联）。 */
    @Select("""
            <script>
            SELECT COALESCE(SUM(b.size), 0) FROM `file_blob` b
            WHERE b.id IN (
              SELECT DISTINCT v.blob_id FROM `asset_version` v
              JOIN `asset` a ON a.id = v.asset_id
              <where>
                <if test="projectId != null">AND a.project_id = #{projectId}</if>
              </where>
              AND v.blob_id IS NOT NULL
            )
            </script>
            """)
    long physicalBytes(@Param("projectId") Long projectId);

    /** 素材计数（非回收站口径——回收站素材仍在库，占用不变，故此处含全部状态）。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM `asset` a
            <where>
              <if test="projectId != null">AND a.project_id = #{projectId}</if>
            </where>
            </script>
            """)
    long assetCount(@Param("projectId") Long projectId);

    /** 版本计数。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM `asset_version` v
            JOIN `asset` a ON a.id = v.asset_id
            <where>
              <if test="projectId != null">AND a.project_id = #{projectId}</if>
            </where>
            </script>
            """)
    long versionCount(@Param("projectId") Long projectId);

    /** 项目占用 Top（字节数倒序；limit 由调用方给出）。 */
    @Select("""
            <script>
            SELECT a.project_id AS project_id,
                   p.name AS project_name,
                   COALESCE(SUM(v.size), 0) AS logical_bytes,
                   COUNT(DISTINCT a.id) AS asset_count
            FROM `asset` a
            JOIN `asset_version` v ON v.asset_id = a.id
            LEFT JOIN `project` p ON p.id = a.project_id
            <where>
              <if test="projectId != null">AND a.project_id = #{projectId}</if>
            </where>
            GROUP BY a.project_id, p.name
            ORDER BY logical_bytes DESC, a.project_id ASC
            LIMIT #{limit}
            </script>
            """)
    List<Map<String, Object>> topProjectsByBytes(@Param("projectId") Long projectId,
                                                   @Param("limit") int limit);

    /** 类型分布（12 大类；字节和 + 素材数）。 */
    @Select("""
            <script>
            SELECT a.type AS type,
                   COUNT(DISTINCT a.id) AS asset_count,
                   COALESCE(SUM(a.size), 0) AS current_bytes
            FROM `asset` a
            <where>
              <if test="projectId != null">AND a.project_id = #{projectId}</if>
            </where>
            GROUP BY a.type
            ORDER BY current_bytes DESC, a.type ASC
            </script>
            """)
    List<Map<String, Object>> typeDistribution(@Param("projectId") Long projectId);
}
