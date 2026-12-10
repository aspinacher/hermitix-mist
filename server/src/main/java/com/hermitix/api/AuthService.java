package com.hermitix.api;

import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.ProjectMemberMapper;
import com.hermitix.domain.mapper.SessionMapper;
import com.hermitix.domain.mapper.UserMapper;
import com.hermitix.domain.model.ProjectMember;
import com.hermitix.domain.model.Session;
import com.hermitix.domain.model.User;
import com.hermitix.security.PasswordHasher;
import com.hermitix.security.TokenGenerator;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 认证领域服务（M0，TASK-005）。
 *
 * <p>契约（20 §四 4.1~4.3）+ 口径：
 * - 登录：校验口令 → 失败计数持久化（成功后清零、固定窗口；达阈值置 login_locked_until，TC-0009 重启不绕过）
 *   → 签发不透明 token（64 hex）落 session → 写审计（action=LOGIN，M6 必记七类）；
 * - 状态机（M1 账户状态字典）：ACTIVE 才放行，DISABLED 直接 1002（不禁用即删会话的 R1 变体由禁用流程处理）；
 * - 登出：Bearer token 作废（DELETE）+ action=LOGOUT；
 * - 改密：旧口令校验 → 更新 password_hash → 默认失效该用户其他会话（仅当前会话保留，20 §4.3）。
 *
 * <p>审计写入由 AuditRecorder 注入（M6 双轨：本服务只负责业务轨调用点；
 * 不写审计流水的外键/表结构以 19 §4.15 为准，TASK-006 前以 Supplier 占位——审计接入点先立）。
 */
public final class AuthService {

    private static final Logger LOG = LoggerFactory.getLogger(AuthService.class);

    /** 认证失败错误码（20 §三 错误码字典）。 */
    public static final String ERR_INVALID_CREDENTIAL = "1001";
    public static final String ERR_ACCOUNT_DISABLED = "1002";
    public static final String ERR_LOGIN_LOCKED = "1003";
    public static final String ERR_BAD_REQUEST = "2001";
    public static final String ERR_TOKEN_INVALID = "1004";
    /** 20 §3.1：1005=未认证（Authorization 头缺失/畸形；TASK-014 契约对齐拆分）。 */
    public static final String ERR_TOKEN_MISSING = "1005";

    /** 领域异常：携带错误码，handler 层转换为 HTTP 响应。 */
    public static final class AuthException extends RuntimeException {
        private final String code;

        public AuthException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private final TxTemplate tx;
    private final PasswordHasher hasher;
    final TokenGenerator tokenGenerator;
    private final int sessionExpireHours;
    private final int maxAttempts;
    private final int lockMinutes;
    private final Supplier<AuditRecorder> auditRecorder;

    public AuthService(ConfigLoader config, TxTemplate tx, PasswordHasher hasher,
                       Supplier<AuditRecorder> auditRecorder) {
        this.tx = tx;
        this.hasher = hasher;
        this.tokenGenerator = new TokenGenerator();
        this.sessionExpireHours = config.getInt("session.expire-hours");
        this.maxAttempts = config.getInt("auth.login.max-attempts");
        this.lockMinutes = config.getInt("auth.login.lock-minutes");
        this.auditRecorder = auditRecorder;
    }

    /** 20 §4.1：登录。成功返回 token+expire_at+user；失败按错误码抛 AuthException。 */
    public Map<String, Object> login(String username, String password, String clientInfo) {
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new AuthException(ERR_BAD_REQUEST, "username/password 必填");
        }
        return tx.inTx(session -> {
            UserMapper users = session.getMapper(UserMapper.class);
            SessionMapper sessions = session.getMapper(SessionMapper.class);
            User user = users.selectByUsername(username);
            if (user == null) {
                // 用户不存在按凭据无效处理（不泄露账号存在性）
                throw new AuthException(ERR_INVALID_CREDENTIAL, "用户名或口令错误");
            }
            // 锁定判定（查询层 expire_at > NOW(0) 等效：本地时间比较，时钟源服务端单点）
            if (user.getLoginLockedUntil() != null && user.getLoginLockedUntil().isAfter(LocalDateTime.now())) {
                throw new AuthException(ERR_LOGIN_LOCKED, "登录锁定中，请稍后再试");
            }
            if (!hasher.matches(password, user.getPasswordHash())) {
                int fail = (user.getLoginFailCount() == null ? 0 : user.getLoginFailCount()) + 1;
                LocalDateTime lockedUntil = fail >= maxAttempts ? LocalDateTime.now().plusMinutes(lockMinutes) : null;
                users.updateLoginFailure(user.getId(), fail, lockedUntil);
                // 失败计数必须落库（TC-0009 重启不绕过）：显式提交，不随登录失败的业务异常回滚
                session.commit();
                if (lockedUntil != null) {
                    LOG.warn("登录锁定置位: userId={} 达阈值 {}（{} 分钟）", user.getId(), maxAttempts, lockMinutes);
                    throw new AuthException(ERR_LOGIN_LOCKED, "登录锁定中，请稍后再试");
                }
                throw new AuthException(ERR_INVALID_CREDENTIAL, "用户名或口令错误");
            }
            if (!"ACTIVE".equals(user.getStatus())) {
                throw new AuthException(ERR_ACCOUNT_DISABLED, "账户已禁用");
            }
            // 成功：失败计数清零（含历史锁定置位解除）
            users.updateLoginFailure(user.getId(), 0, null);
            // 签发会话（不透明随机串；uk_token 碰撞重试一次）
            String token = tokenGenerator.nextToken();
            Session ses = new Session();
            ses.setToken(token);
            ses.setUserId(user.getId());
            ses.setExpireAt(LocalDateTime.now().plusHours(sessionExpireHours));
            ses.setClientInfo(clientInfo);
            sessions.insert(ses);
            user.setLastLoginAt(LocalDateTime.now());
            auditRecorder.get().record(session, user.getId(), "LOGIN", "USER", user.getId(), null, null);
            // TASK-037：下发项目角色列表（端侧详设 §3.9 账户菜单「角色（服务端下发，外显用）」；
            // P10 回收站入口按「项目管理员/系统管理员渲染」——客户端需据此判定入口可见性）。
            List<Map<String, Object>> projectRoles = new ArrayList<>();
            for (ProjectMember pm : session.getMapper(ProjectMemberMapper.class)
                    .selectByUser(user.getId())) {
                projectRoles.add(Map.of(
                        "project_id", pm.getProjectId(),
                        "project_role", pm.getProjectRole()));
            }
            return Map.of(
                    "token", token,
                    "expire_at", ses.getExpireAt(),
                    "user", Map.of(
                            "id", user.getId(),
                            "username", user.getUsername(),
                            "display_name", Optional.ofNullable(user.getDisplayName()).orElse(""),
                            "global_role", user.getGlobalRole(),
                            "project_roles", projectRoles));
        });
    }

    /** 20 §4.2：登出。token 作废（按 id+user 删，T11 单点失效）。 */
    public void logout(String token) {
        if (token == null || token.isBlank()) {
            throw new AuthException(ERR_TOKEN_MISSING, "缺少 Bearer Token");
        }
        tx.inTxVoid(session -> {
            SessionMapper sessions = session.getMapper(SessionMapper.class);
            Session ses = sessions.selectByToken(token);
            if (ses == null) {
                throw new AuthException(ERR_TOKEN_INVALID, "Token 无效");
            }
            if (ses.getExpireAt().isBefore(LocalDateTime.now())) {
                throw new AuthException(ERR_TOKEN_INVALID, "Token 已过期");
            }
            sessions.deleteByIdAndUser(ses.getId(), ses.getUserId());
            auditRecorder.get().record(session, ses.getUserId(), "LOGOUT", "USER", ses.getUserId(), null, null);
        });
    }

    /** 20 §4.3：改密。旧口令校验后更新；默认失效该用户其他会话（仅当前会话保留）。 */
    public void changePassword(String token, String oldPassword, String newPassword) {
        if (oldPassword == null || oldPassword.isBlank() || newPassword == null || newPassword.isBlank()) {
            throw new AuthException(ERR_BAD_REQUEST, "old_password/new_password 必填");
        }
        tx.inTxVoid(session -> {
            SessionMapper sessions = session.getMapper(SessionMapper.class);
            Session ses = sessions.selectByToken(token);
            if (ses == null) {
                throw new AuthException(ERR_TOKEN_INVALID, "Token 无效");
            }
            if (ses.getExpireAt().isBefore(LocalDateTime.now())) {
                throw new AuthException(ERR_TOKEN_INVALID, "Token 已过期");
            }
            UserMapper users = session.getMapper(UserMapper.class);
            User user = users.selectById(ses.getUserId());
            if (!hasher.matches(oldPassword, user.getPasswordHash())) {
                throw new AuthException(ERR_INVALID_CREDENTIAL, "旧口令错误");
            }
            user.setPasswordHash(hasher.hash(newPassword));
            users.updatePasswordHash(user.getId(), user.getPasswordHash());
            // 默认口径：失效其他会话（保留当前）
            sessions.deleteOthersByUser(ses.getUserId(), ses.getId());
            auditRecorder.get().record(session, user.getId(), "PASSWORD_CHANGE", "USER", user.getId(), null, null);
        });
    }

    /**
     * 审计记录点（M6 双轨接入；TASK-032 起为真实 audit_log 写入）。
     *
     * <p>签名为何带操作者（audit_log.user_id NOT NULL，19 §4.15）：审计行必须能
     * 回答「谁做的」——操作者是审计的第一要件，不可由调用方省略或由实现方猜测。
     * 实现见 {@link AuditTrailWriter}（与业务写同事务，只增不改）。
     *
     * <p>action 取 dict.audit_action 的码（值域单一事实源在 dict 表，R4 反硬编码）。
     *
     * @param operatorUserId 操作者 user_id（必填；null 视为调用方缺陷，实现应显式失败）
     * @param detailJson     上下文 JSON（R6：事件类型 + 对象引用 + 上下文；可为 null）
     */
    public interface AuditRecorder {
        void record(SqlSession session, Long operatorUserId, String action, String targetType,
                    Long targetId, Long projectId, String detailJson);
    }
}