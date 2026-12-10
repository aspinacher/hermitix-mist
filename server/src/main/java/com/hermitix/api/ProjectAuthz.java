package com.hermitix.api;

import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.ProjectMemberMapper;
import com.hermitix.net.AuthContext;

/**
 * 项目级权限校验（TASK-015 提取，TASK-016 起多端点族复用；02 §5 隔离口径）。
 *
 * <p>三条判定：requireSysAdmin（全局角色）/ requireProjectAdmin（项目管理员或系统管理员）/
 * requireMemberOrSysAdmin（项目成员或系统管理员）。均以会话通道身份为输入——
 * AuthFilter 已挂 AuthContext，本类只做角色查询与断言，不重复解析 Token。
 */
public final class ProjectAuthz {

    private final TxTemplate tx;

    public ProjectAuthz(TxTemplate tx) {
        this.tx = tx;
    }

    public void requireSysAdmin(AuthContext ctx) {
        if (ctx.channel() != AuthContext.Channel.SESSION || ctx.identity() == null
                || !"SYS_ADMIN".equals(ctx.identity().globalRole())) {
            throw new AuthException("1006", "需系统管理员权限");
        }
    }

    public void requireProjectAdmin(AuthContext ctx, long projectId) {
        if (ctx.channel() != AuthContext.Channel.SESSION || ctx.identity() == null) {
            throw new AuthException("1006", "需会话通道");
        }
        if ("SYS_ADMIN".equals(ctx.identity().globalRole())) {
            return;
        }
        String role = tx.inTx(s -> {
            var m = s.getMapper(ProjectMemberMapper.class)
                    .selectByProjectAndUser(projectId, ctx.identity().userId());
            return m == null ? null : m.getProjectRole();
        });
        if (role == null || !"PROJECT_ADMIN".equals(role)) {
            throw new AuthException("1006", "需项目管理员或系统管理员权限");
        }
    }

    public void requireMemberOrSysAdmin(AuthContext ctx, long projectId) {
        if (ctx.channel() != AuthContext.Channel.SESSION || ctx.identity() == null) {
            throw new AuthException("1006", "需会话通道");
        }
        if ("SYS_ADMIN".equals(ctx.identity().globalRole())) {
            return;
        }
        boolean isMember = tx.inTx(s -> s.getMapper(ProjectMemberMapper.class)
                .selectByProjectAndUser(projectId, ctx.identity().userId()) != null);
        if (!isMember) {
            throw new AuthException("4001", "项目不存在或无权限");
        }
    }

    /** 权限异常（与各服务的领域异常同构：code + message）。 */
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
}