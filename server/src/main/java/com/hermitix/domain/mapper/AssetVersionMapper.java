package com.hermitix.domain.mapper;

import com.hermitix.domain.model.AssetVersion;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * asset_version 表最小 CRUD（TASK-009 五域之三，M4）。
 * uk_version=(asset_id, version_no) 素材内单调（T4 事务保证）；版本链只增不减（无删除路径）。
 */
public interface AssetVersionMapper {

    @Insert("""
            INSERT INTO `asset_version` (asset_id, version_no, blob_id, size, comment,
                                         change_type, status, created_by, created_at)
            VALUES (#{assetId}, #{versionNo}, #{blobId}, #{size}, #{comment},
                    #{changeType}, #{status}, #{createdBy}, CURRENT_TIMESTAMP(0))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(AssetVersion version);

    @Select("SELECT * FROM `asset_version` WHERE id = #{id}")
    AssetVersion selectById(@Param("id") long id);

    @Select("SELECT * FROM `asset_version` WHERE asset_id = #{assetId} ORDER BY version_no")
    java.util.List<AssetVersion> selectByAsset(@Param("assetId") long assetId);

    @Select("SELECT COALESCE(MAX(version_no), 0) FROM `asset_version` WHERE asset_id = #{assetId}")
    int selectMaxVersionNo(@Param("assetId") long assetId);

    /** TASK-020：审核结论迁移版本状态（PENDING→APPROVED/REJECTED）。 */
    @Update("UPDATE `asset_version` SET status = #{status} WHERE id = #{id}")
    int updateStatus(@Param("id") long id, @Param("status") String status);

    /** TASK-019：版本历史分页（版本链只增不减，行数无界；按 version_no 倒序）。 */
    @Select("SELECT * FROM `asset_version` WHERE asset_id = #{assetId} ORDER BY version_no DESC LIMIT #{limit} OFFSET #{offset}")
    java.util.List<com.hermitix.domain.model.AssetVersion> selectPageByAsset(
            @Param("assetId") long assetId, @Param("limit") int limit, @Param("offset") int offset);

    @Select("SELECT COUNT(*) FROM `asset_version` WHERE asset_id = #{assetId}")
    long countByAsset(@Param("assetId") long assetId);

    /** TASK-023：blob 引用计数（彻底删除时判断 ref 归零且无版本引用）。 */
    @Select("SELECT COUNT(*) FROM `asset_version` WHERE blob_id = #{blobId}")
    long countByBlob(@Param("blobId") long blobId);

    /** TASK-023：彻底删除版本链（素材聚合终态）。 */
    @org.apache.ibatis.annotations.Delete("DELETE FROM `asset_version` WHERE asset_id = #{assetId}")
    int deleteByAsset(@Param("assetId") long assetId);
}
