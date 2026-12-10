package com.hermitix.domain.mapper;

import com.hermitix.domain.model.ExportTask;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * export_task 表访问（M6 导出任务；TASK-034；19 §四 管理聚合：只增不改 + 状态流转）。
 *
 * <p>注解式 Mapper（无 XML）——每个方法有且只有一个 @Select/@Update/@Insert/@Delete，
 * 多注解叠放会让 MyBatis 抛 conflicting annotations。
 */
public interface ExportTaskMapper {

    @Insert("""
            INSERT INTO `export_task` (project_id, user_id, view_type, status, row_count, file_path, error_msg, created_at, finished_at)
            VALUES (#{projectId}, #{userId}, #{viewType}, #{status}, #{rowCount}, #{filePath}, #{errorMsg},
                    CURRENT_TIMESTAMP(0), #{finishedAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(ExportTask task);

    @Select("SELECT * FROM `export_task` WHERE id = #{id}")
    ExportTask selectById(@Param("id") long id);

    /** 完成态落定（行数 + 产物路径 + 完成时刻）。 */
    @Update("""
            UPDATE `export_task` SET status = 'DONE', row_count = #{rowCount}, file_path = #{filePath}, progress = 100,
              finished_at = CURRENT_TIMESTAMP(0) WHERE id = #{id}
            """)
    int markDone(@Param("id") long id,
                 @Param("rowCount") int rowCount,
                 @Param("filePath") String filePath);

    /** 失败态落定（原因可见，不静默吞）。 */
    @Update("""
            UPDATE `export_task` SET status = 'FAILED', error_msg = #{errorMsg},
              finished_at = CURRENT_TIMESTAMP(0) WHERE id = #{id}
            """)
    int markFailed(@Param("id") long id, @Param("errorMsg") String errorMsg);

    /**
     * TASK-039：进度回写（0~100 百分比 + 阶段说明）。
     *
     * <p>设计依据：端侧详设 §3.9「导出任务化入下载队列（视图 F 可见进度）」。
     */
    @Update("""
            UPDATE `export_task` SET progress = #{progress}, progress_note = #{progressNote}
            WHERE id = #{id} AND status = 'RUNNING'
            """)
    int updateProgress(@Param("id") long id,
                       @Param("progress") int progress,
                       @Param("progressNote") String progressNote);

    /** 项目内导出任务列表（按创建时间倒序，分页）。 */
    @Select("""
            SELECT * FROM `export_task` WHERE project_id = #{projectId}
            ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}
            """)
    java.util.List<ExportTask> selectPageByProject(@Param("projectId") long projectId,
                                                    @Param("limit") int limit,
                                                    @Param("offset") int offset);

    /**
     * TASK-043：超期导出任务扫描（F6.5 清理任务数据源）。
     *
     * <p>口径：终态（DONE/FAILED）且 finished_at 早于 cutoff——运行中的任务不清理。
     */
    @Select("""
            SELECT * FROM `export_task`
            WHERE status IN ('DONE', 'FAILED') AND finished_at IS NOT NULL AND finished_at < #{cutoff}
            ORDER BY finished_at ASC LIMIT #{limit}
            """)
    java.util.List<ExportTask> selectExpired(@Param("cutoff") java.time.LocalDateTime cutoff,
                                            @Param("limit") int limit);

    /**
     * TASK-043：设置完成时刻（测试造超期数据用；生产路径由 markDone/markFailed 落定）。
     */
    @Update("UPDATE `export_task` SET finished_at = #{finishedAt} WHERE id = #{id}")
    int markFinishedForTest(@Param("id") long id,
                           @Param("finishedAt") java.time.LocalDateTime finishedAt);

    /** TASK-043：删除导出任务行（产物文件由调用方先删——文件删失败则不删行）。 */
    @Delete("DELETE FROM `export_task` WHERE id = #{id}")
    int deleteById(@Param("id") long id);
}
