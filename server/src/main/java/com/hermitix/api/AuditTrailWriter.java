package com.hermitix.api;

import com.hermitix.domain.mapper.AuditLogMapper;
import com.hermitix.domain.model.AuditLog;
import org.apache.ibatis.session.SqlSession;

/**
 * 审计写入器（M6 F6.2 安全轨；TASK-032 审计轨真落地）。
 *
 * <p>口径（19 §四 4.15 / 19 §六 T15 / 02 §7.2）：
 * <ul>
 *   <li><b>双轨不可互替</b>：业务轨（asset_review 等）与安全轨（audit_log）各自独立，
 *       审核记录不替代审计记录，反之亦然；</li>
 *   <li><b>同事务写入</b>：审计行与业务写在同一 SqlSession 内提交——业务回滚则审计
 *       一并回滚（不会出现「业务失败但留下审计」的假记录）；</li>
 *   <li><b>只增不改</b>：本类只提供 INSERT，无 UPDATE/DELETE 路径；</li>
 *   <li><b>操作者必填</b>：audit_log.user_id NOT NULL，写入前显式校验操作者非空，
 *       缺失即抛错而非写 0（避免出现无主审计行）；</li>
 *   <li><b>动作值域</b>：action 取 dict.audit_action 的码（值域单一事实源在 dict 表，
 *       R4 反硬编码）；detail_json 承载细粒度上下文（R6）。</li>
 * </ul>
 *
 * <p>原实现为 MistServer 中的 {@code LOG.debug} 占位——审计调用点齐全但 audit_log
 * 表从未被写入，属「声明与事实不符」。本类是该占位的真实替换。
 */
public final class AuditTrailWriter implements AuthService.AuditRecorder {

    /** 上下文 JSON 的最大长度（防止 detail_json 超长导致写入失败）。 */
    private static final int MAX_DETAIL_LENGTH = 4000;

    @Override
    public void record(SqlSession session, Long operatorUserId, String action, String targetType,
                       Long targetId, Long projectId, String detailJson) {
        if (operatorUserId == null) {
            throw new IllegalStateException("审计写入缺操作者（audit_log.user_id NOT NULL）: action=" + action);
        }
        if (action == null || action.isBlank()) {
            throw new IllegalStateException("审计写入缺动作码: operator=" + operatorUserId);
        }
        AuditLog log = new AuditLog();
        log.setUserId(operatorUserId);
        log.setAction(action);
        log.setTargetType(targetType);
        log.setTargetId(targetId);
        log.setProjectId(projectId);
        log.setDetailJson(normalizeDetail(detailJson));
        // mapper 取自当前事务的 SqlSession——审计行与业务行同事务提交/回滚
        session.getMapper(AuditLogMapper.class).insert(log);
    }

    /**
     * 上下文归一为合法 JSON。
     *
     * <p>为什么必须归一：detail_json 是 MySQL JSON 列（19 §4.15），而调用点传的是
     * 「key=value」形式的明文串（如 "versions=2"）——直接落库会被 MySQL 8 严格模式拒绝
     * （Invalid JSON text）。因此本方法把明文串包成 {@code {"detail":"..."}} 形式；
     * 已是合法 JSON 的原样保留（调用方可直接传 JSON 上下文）。
     *
     * <p>超长截断并标注（不静默丢数据——截断可见）。
     */
    private static String normalizeDetail(String detailJson) {
        if (detailJson == null) {
            return null;
        }
        String trimmed = detailJson.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > MAX_DETAIL_LENGTH) {
            trimmed = trimmed.substring(0, MAX_DETAIL_LENGTH) + "...";
        }
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return trimmed;
        }
        return "{\"detail\":\"" + escapeJsonString(trimmed) + "\"}";
    }

    /** JSON 字符串转义（引号/反斜杠/控制字符）。 */
    private static String escapeJsonString(String raw) {
        StringBuilder sb = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
