package com.hermitix.domain.mapper;

import com.hermitix.domain.model.AuditLog;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/**
 * audit_log 表访问（M6 审计；19 §4.15 V1 DDL：只增不改）。
 *
 * <p>写入用纯 INSERT——审计写入与业务写入同事务（19 §六 T15：INSERT audit_log 与业务写
 * 同事务边界），因此不设独立连接。
 *
 * <p>查询侧分页且强制带过滤条件（20 §5.1 audit-logs：按项目/用户/动作/时间窗筛选 + 分页；
 * 180 天保留期内行数无界，禁止全量返回）。
 *
 * <p><b>XML 转义纪律</b>：注解式 SQL 走 MyBatis XML 解析器，{@code <} 必须写 {@code <}
 * ——既有 mapper（如 AssetMapper）同款约束。
 */
public interface AuditLogMapper {

    @Insert("""
            INSERT INTO `audit_log` (user_id, action, target_type, target_id, project_id, detail_json, created_at)
            VALUES (#{userId}, #{action}, #{targetType}, #{targetId}, #{projectId}, #{detailJson}, CURRENT_TIMESTAMP(0))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(AuditLog log);

    /** 分页查询（过滤条件全为可选；排序按 id 倒序＝发生时间倒序，同秒内以自增序稳定）。 */
    @Select("""
            <script>
            SELECT * FROM `audit_log`
            <where>
              <if test="projectId != null">AND project_id = #{projectId}</if>
              <if test="userId != null">AND user_id = #{userId}</if>
              <if test="action != null and action != ''">AND action = #{action}</if>
              <if test="fromTime != null">AND created_at >= #{fromTime}</if>
              <if test="toTime != null">AND created_at &lt;= #{toTime}</if>
            </where>
            ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<AuditLog> selectPage(@Param("projectId") Long projectId,
                               @Param("userId") Long userId,
                               @Param("action") String action,
                               @Param("fromTime") LocalDateTime fromTime,
                               @Param("toTime") LocalDateTime toTime,
                               @Param("limit") int limit,
                               @Param("offset") int offset);

    /** 与 {@link #selectPage} 同过滤条件的总数（分页语义：list + total）。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM `audit_log`
            <where>
              <if test="projectId != null">AND project_id = #{projectId}</if>
              <if test="userId != null">AND user_id = #{userId}</if>
              <if test="action != null and action != ''">AND action = #{action}</if>
              <if test="fromTime != null">AND created_at >= #{fromTime}</if>
              <if test="toTime != null">AND created_at &lt;= #{toTime}</if>
            </where>
            </script>
            """)
    long countFiltered(@Param("projectId") Long projectId,
                       @Param("userId") Long userId,
                       @Param("action") String action,
                       @Param("fromTime") LocalDateTime fromTime,
                       @Param("toTime") LocalDateTime toTime);
}
