package com.hermitix.domain.mapper;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/**
 * 导出三视图数据查询（M6 F6.3；TASK-034）。
 *
 * <p>三视图（需求文档系统管理模块「导出三视图」）：
 * <ol>
 *   <li><b>ASSETS 资产清单</b>——一行一素材（大类/目录/标签/授权状态/当前版本号/大小）；</li>
 *   <li><b>VERSIONS 版本历史</b>——版本号/变更类型/上传人/时间/大小/哈希前 8 位；</li>
 *   <li><b>LICENSES 授权台账</b>——授权字段全量 + 到期状态。</li>
 * </ol>
 *
 * <p>隔离：全部查询强制带 project_id（F2.4）；分批拉取（limit/offset 由调用方给，
 * 流式写出不一次性载入内存）。
 */
public interface ExportViewMapper {

    /** 资产清单视图。 */
    @Select("""
            <script>
            SELECT a.id AS id,
                   a.name AS name,
                   a.type AS type,
                   c.name AS category,
                   a.description AS description,
                   a.license_source AS license_source,
                   a.license_type AS license_type,
                   a.license_expire_at AS license_expire_at,
                   a.size AS size,
                   a.created_at AS created_at,
                   a.updated_at AS updated_at,
                   v.version_no AS current_version_no
            FROM `asset` a
            LEFT JOIN `category` c ON c.id = a.category_id
            LEFT JOIN `asset_version` v ON v.id = a.current_version_id
            WHERE a.project_id = #{projectId}
            ORDER BY a.id
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<Map<String, Object>> assetRows(@Param("projectId") long projectId,
                                         @Param("limit") int limit,
                                         @Param("offset") int offset);

    /** 资产清单总行数。 */
    @Select("SELECT COUNT(*) FROM `asset` WHERE project_id = #{projectId}")
    long countAssets(@Param("projectId") long projectId);

    /** 版本历史视图（哈希前 8 位来自 file_blob.content 寻址键）。 */
    @Select("""
            <script>
            SELECT v.asset_id AS asset_id,
                   a.name AS asset_name,
                   v.version_no AS version_no,
                   v.change_type AS change_type,
                   v.created_by AS created_by,
                   v.created_at AS created_at,
                   v.size AS size,
                   v.comment AS comment,
                   SUBSTRING(b.hash, 1, 8) AS hash_prefix
            FROM `asset_version` v
            JOIN `asset` a ON a.id = v.asset_id
            LEFT JOIN `file_blob` b ON b.id = v.blob_id
            WHERE a.project_id = #{projectId}
            ORDER BY v.asset_id, v.version_no
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<Map<String, Object>> versionRows(@Param("projectId") long projectId,
                                           @Param("limit") int limit,
                                           @Param("offset") int offset);

    /** 版本历史总行数。 */
    @Select("""
            SELECT COUNT(*) FROM `asset_version` v
            JOIN `asset` a ON a.id = v.asset_id
            WHERE a.project_id = #{projectId}
            """)
    long countVersions(@Param("projectId") long projectId);

    /** 授权台账视图（仅已登记授权的素材——授权三字段任一非空）。 */
    @Select("""
            <script>
            SELECT a.id AS asset_id,
                   a.name AS asset_name,
                   a.license_source AS license_source,
                   a.license_type AS license_type,
                   a.license_expire_at AS license_expire_at
            FROM `asset` a
            WHERE a.project_id = #{projectId}
              AND (a.license_source IS NOT NULL OR a.license_type IS NOT NULL
                   OR a.license_expire_at IS NOT NULL)
            ORDER BY a.id
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<Map<String, Object>> licenseRows(@Param("projectId") long projectId,
                                           @Param("limit") int limit,
                                           @Param("offset") int offset);

    /** 授权台账总行数。 */
    @Select("""
            SELECT COUNT(*) FROM `asset` a
            WHERE a.project_id = #{projectId}
              AND (a.license_source IS NOT NULL OR a.license_type IS NOT NULL
                   OR a.license_expire_at IS NOT NULL)
            """)
    long countLicenses(@Param("projectId") long projectId);
}
