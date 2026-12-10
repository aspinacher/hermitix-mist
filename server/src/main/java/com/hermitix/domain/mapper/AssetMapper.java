package com.hermitix.domain.mapper;

import com.hermitix.domain.model.Asset;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Map;

/**
 * asset 表最小 CRUD（TASK-009 五域之二，M3 核心表）。
 *
 * <p>uk_asset（project_id, category_id, name）= G-B02 同名判定（含回收站占位）；
 * 软删除 = status 翻 DELETED（不释放名称、不物理删）；version_no 单调由 T4 事务保证（不在此 CRUD）。
 */
public interface AssetMapper {

    @Insert("""
            INSERT INTO `asset` (project_id, category_id, name, type, size, status,
                                 description, license_source, license_type, license_expire_at,
                                 current_version_id, created_by, created_at, updated_at)
            VALUES (#{projectId}, #{categoryId}, #{name}, #{type}, #{size}, #{status},
                    #{description}, #{licenseSource}, #{licenseType}, #{licenseExpireAt},
                    #{currentVersionId}, #{createdBy}, CURRENT_TIMESTAMP(0), CURRENT_TIMESTAMP(0))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(Asset asset);

    @Select("SELECT * FROM `asset` WHERE id = #{id}")
    Asset selectById(@Param("id") long id);

    @Select("SELECT * FROM `asset` WHERE project_id = #{projectId} AND category_id = #{categoryId} AND name = #{name}")
    Asset selectByUk(@Param("projectId") long projectId,
                    @Param("categoryId") long categoryId,
                    @Param("name") String name);

    @Update("UPDATE `asset` SET size = #{size}, current_version_id = #{currentVersionId}, updated_at = CURRENT_TIMESTAMP(0) WHERE id = #{id}")
    int updateCurrentVersion(@Param("id") long id,
                            @Param("size") long size,
                            @Param("currentVersionId") Long currentVersionId);

    @Update("UPDATE `asset` SET status = #{status}, updated_at = CURRENT_TIMESTAMP(0) WHERE id = #{id}")
    int updateStatus(@Param("id") long id, @Param("status") String status);

    /** TASK-016：目录引用素材计数（删除断言——asset.category_id 直挂）。 */
    @Select("SELECT COUNT(*) FROM `asset` WHERE category_id = #{categoryId}")
    int countByCategory(@Param("categoryId") long categoryId);

    /** TASK-017：项目素材列表（动态筛选+分页；project_id 隔离强制）。 */
    @Select("""
            <script>
            SELECT * FROM `asset` WHERE project_id = #{projectId}
            <if test="categoryId != null"> AND category_id = #{categoryId}</if>
            <if test="type != null"> AND type = #{type}</if>
            <if test="status != null"> AND status = #{status}</if>
            <if test="status == null"> AND status &lt;&gt; 'DELETED'</if>
            <if test="kw != null"> AND name LIKE #{kw}</if>
            <if test="licenseExpiring"> AND license_expire_at IS NOT NULL AND license_expire_at &lt; #{licenseExpireBefore}</if>
            <if test="tagId != null"> AND id IN (SELECT asset_id FROM `asset_tag` WHERE tag_id = #{tagId})</if>
            <choose>
                <when test='sort == "name_asc"'>ORDER BY name ASC, id ASC</when>
                <when test='sort == "size_desc"'>ORDER BY size DESC, id DESC</when>
                <otherwise>ORDER BY updated_at DESC, id DESC</otherwise>
            </choose> LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    java.util.List<com.hermitix.domain.model.Asset> selectPageByProject(
            @Param("projectId") long projectId,
            @Param("categoryId") Long categoryId,
            @Param("type") String type,
            @Param("status") String status,
            @Param("kw") String kw,
            @Param("licenseExpireBefore") java.time.LocalDateTime licenseExpireBefore,
            @Param("licenseExpiring") boolean licenseExpiring,
            @Param("tagId") Long tagId,
            @Param("sort") String sort,
            @Param("limit") int limit,
            @Param("offset") int offset);

    /** TASK-017：同筛选计数（分页 total）。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM `asset` WHERE project_id = #{projectId}
            <if test="categoryId != null"> AND category_id = #{categoryId}</if>
            <if test="type != null"> AND type = #{type}</if>
            <if test="status != null"> AND status = #{status}</if>
            <if test="status == null"> AND status &lt;&gt; 'DELETED'</if>
            <if test="kw != null"> AND name LIKE #{kw}</if>
            <if test="licenseExpiring"> AND license_expire_at IS NOT NULL AND license_expire_at &lt; #{licenseExpireBefore}</if>
            <if test="tagId != null"> AND id IN (SELECT asset_id FROM `asset_tag` WHERE tag_id = #{tagId})</if>
            </script>
            """)
    long countByProject(
            @Param("projectId") long projectId,
            @Param("categoryId") Long categoryId,
            @Param("type") String type,
            @Param("status") String status,
            @Param("kw") String kw,
            @Param("licenseExpireBefore") java.time.LocalDateTime licenseExpireBefore,
            @Param("licenseExpiring") boolean licenseExpiring,
            @Param("tagId") Long tagId);

    /** TASK-017：信息编辑（改名/移动目录/描述；uk_asset 冲突 3004 由服务层预检+DB 兜底）。 */
    @Update("""
            UPDATE `asset` SET category_id = #{categoryId}, name = #{name}, description = #{description},
                  license_source = COALESCE(#{licenseSource}, license_source),
                  license_type = COALESCE(#{licenseType}, license_type),
                  license_expire_at = COALESCE(#{licenseExpireAt}, license_expire_at),
                  updated_at = CURRENT_TIMESTAMP(0)
            WHERE id = #{id} AND project_id = #{projectId}
            """)
    int updateInfo(@Param("id") long id, @Param("projectId") long projectId,
                 @Param("categoryId") long categoryId, @Param("name") String name,
                 @Param("description") String description,
                 @Param("licenseSource") String licenseSource,
                 @Param("licenseType") String licenseType,
                 @Param("licenseExpireAt") java.time.LocalDateTime licenseExpireAt);

    /** TASK-017：状态更新（项目隔离版；软删除/恢复）。 */
    /** TASK-023：回收站彻底删除（M3 状态机终态；先版本/blob 递减清理后物理删行）。 */
    @org.apache.ibatis.annotations.Delete("DELETE FROM `asset` WHERE id = #{id}")
    int deleteById(@Param("id") long id);

    @Update("UPDATE `asset` SET status = #{status}, updated_at = CURRENT_TIMESTAMP(0) WHERE id = #{id} AND project_id = #{projectId}")
    int updateStatusScoped(@Param("id") long id, @Param("projectId") long projectId,
                        @Param("status") String status);

    /** TASK-028：批量移动单条（uk 冲突由服务层预检；项目隔离；排除回收站）。 */
    @Update("UPDATE `asset` SET category_id = #{categoryId}, updated_at = CURRENT_TIMESTAMP(0) "
            + "WHERE id = #{id} AND project_id = #{projectId} AND status <> 'DELETED'")
    int updateCategoryOnly(@Param("id") long id, @Param("projectId") long projectId,
                 @Param("categoryId") long categoryId);

    /**
     * TASK-037：软删除写入回收站元数据（删除人 + 删除时刻）。
     *
     * <p>设计要求（端侧详设 §3.10）：回收站列表项含「删除人 / 删除时间」。
     */
    @Update("UPDATE `asset` SET status = 'DELETED', deleted_by = #{deletedBy}, "
            + "deleted_at = CURRENT_TIMESTAMP(0), updated_at = CURRENT_TIMESTAMP(0) "
            + "WHERE id = #{id} AND project_id = #{projectId}")
    int markDeleted(@Param("id") long id, @Param("projectId") long projectId,
                   @Param("deletedBy") long deletedBy);

    /**
     * TASK-037：恢复时清空回收站元数据（删除人/删除时刻只对回收站态有意义）。
     */
    @Update("UPDATE `asset` SET status = 'NORMAL', deleted_by = NULL, deleted_at = NULL, "
            + "updated_at = CURRENT_TIMESTAMP(0) WHERE id = #{id} AND project_id = #{projectId}")
    int markRestored(@Param("id") long id, @Param("projectId") long projectId);

    /**
     * TASK-037：回收站列表（项目级视图 projectId 非空 / 全局视图 projectId 为空）。
     *
     * <p>列表项字段（端侧详设 §3.10）：素材名/大类/删除人/删除时间/所属项目。
     * 排序：deleted_at 倒序（默认；删除时间最近在前）、名称、大小——与原型视图 I 的排序项一致。
     */
    @Select("""
            <script>
            SELECT a.id AS id,
                   a.name AS name,
                   a.type AS type,
                   a.size AS size,
                   a.deleted_by AS deleted_by,
                   u.display_name AS deleted_by_name,
                   u.username AS deleted_by_username,
                   a.deleted_at AS deleted_at,
                   a.project_id AS project_id,
                   p.name AS project_name,
                   c.name AS category_name
            FROM `asset` a
            LEFT JOIN `user` u ON u.id = a.deleted_by
            LEFT JOIN `project` p ON p.id = a.project_id
            LEFT JOIN `category` c ON c.id = a.category_id
            WHERE a.status = 'DELETED'
            <if test="projectId != null">AND a.project_id = #{projectId}</if>
            <choose>
              <when test='sort == "name"'>ORDER BY a.name ASC, a.id ASC</when>
              <when test='sort == "size"'>ORDER BY a.size DESC, a.id DESC</when>
              <otherwise>ORDER BY a.deleted_at DESC, a.id DESC</otherwise>
            </choose>
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<Map<String, Object>> selectRecyclePage(@Param("projectId") Long projectId,
                                               @Param("sort") String sort,
                                               @Param("limit") int limit,
                                               @Param("offset") int offset);

    /** 回收站总行数（与 selectRecyclePage 同过滤条件）。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM `asset` a
            WHERE a.status = 'DELETED'
            <if test="projectId != null">AND a.project_id = #{projectId}</if>
            </script>
            """)
    long countRecycle(@Param("projectId") Long projectId);
}