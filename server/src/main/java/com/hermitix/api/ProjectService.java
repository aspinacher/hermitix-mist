package com.hermitix.api;

import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.ProjectMapper;
import com.hermitix.domain.mapper.ProjectMemberMapper;
import com.hermitix.domain.mapper.UserMapper;
import com.hermitix.domain.model.Project;
import com.hermitix.domain.model.ProjectMember;
import com.hermitix.domain.model.User;
import com.hermitix.net.AuthContext;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 项目领域服务（TASK-015，M2 F2.1/F2.2/F2.3/F2.5）。
 *
 * <p>端点族：projects 创建/列表/设置/归档 + members 列表/添加/变更/移出（20 §5.2）。
 * 不变量（02 §5）：项目名全局唯一（归档不释放）；成员身份唯一；项目至少一名有效管理员
 *（移除/降级/账号禁用三路径均拒）；查询强制 project_id 隔离（系统管理员例外）。
 *
 * <p>错误码（20 §三）：1006 无权限 / 3001 业务违反（最后管理员等，message 具体化）/
 * 3004 名称占用 / 4001 项目不存在 / 4005 用户不存在；2001 参数缺失。
 */
public final class ProjectService {

    private static final Logger LOG = LoggerFactory.getLogger(ProjectService.class);

    /** 项目角色字典（M2 口径：ADMIN/MEMBER/GUEST）。 */
    public static final Set<String> PROJECT_ROLES = Set.of("PROJECT_ADMIN", "PROJECT_MEMBER", "PROJECT_GUEST");

    public static final String ERR_UNAUTHORIZED = "1006";
    public static final String ERR_BUSINESS = "3001";
    public static final String ERR_NAME_TAKEN = "3004";
    public static final String ERR_PROJECT_NOT_FOUND = "4001";
    public static final String ERR_USER_NOT_FOUND = "4005";
    public static final String ERR_BAD_REQUEST = "2001";

    /** 领域异常：携带错误码，handler 层转换为 HTTP 响应。 */
    public static final class ProjectException extends RuntimeException {
        private final String code;

        public ProjectException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private final TxTemplate tx;
    private final int defaultPageSize;
    private final Supplier<AuthService.AuditRecorder> auditRecorder;
    private final ProjectAuthz authz;

    public ProjectService(TxTemplate tx, int defaultPageSize,
                         Supplier<AuthService.AuditRecorder> auditRecorder) {
        this(tx, defaultPageSize, auditRecorder, new ProjectAuthz(tx));
    }

    public ProjectService(TxTemplate tx, int defaultPageSize,
                         Supplier<AuthService.AuditRecorder> auditRecorder,
                         ProjectAuthz authz) {
        this.tx = tx;
        this.defaultPageSize = defaultPageSize;
        this.auditRecorder = auditRecorder;
        this.authz = authz;
    }

    // ---------------- projects ----------------

    /** 创建项目（仅系统管理员；含指定项目管理员建成员轨；M3 默认目录/标签初始化随 M3 补）。 */
    public Map<String, Object> create(AuthContext ctx, String name, String description,
                                      Long adminUserId) {
        requireSysAdmin(ctx);
        if (name == null || name.isBlank()) {
            throw new ProjectException(ERR_BAD_REQUEST, "项目名称必填");
        }
        if (adminUserId == null) {
            throw new ProjectException(ERR_BAD_REQUEST, "项目管理员必填");
        }
        String trimmed = name.trim();
        return tx.inTx(session -> {
            if (session.getMapper(ProjectMapper.class).selectByName(trimmed) != null) {
                throw new ProjectException(ERR_NAME_TAKEN, "项目名已被占用（归档不释放名称）");
            }
            User admin = session.getMapper(UserMapper.class).selectById(adminUserId);
            if (admin == null) {
                throw new ProjectException(ERR_USER_NOT_FOUND, "指定的项目管理员不存在");
            }
            if (!"ACTIVE".equals(admin.getStatus())) {
                throw new ProjectException(ERR_USER_NOT_FOUND, "指定的项目管理员已禁用");
            }
            Project project = new Project();
            project.setName(trimmed);
            project.setDescription(description == null ? null : description.trim());
            project.setStatus("ACTIVE");
            project.setGuestDownloadEnabled(0);
            project.setCreatedBy(ctx.identity().userId());
            session.getMapper(ProjectMapper.class).insert(project);
            ProjectMember member = new ProjectMember();
            member.setProjectId(project.getId());
            member.setUserId(adminUserId);
            member.setProjectRole("PROJECT_ADMIN");
            member.setCreatedBy(ctx.identity().userId());
            session.getMapper(ProjectMemberMapper.class).insert(member);
            auditRecorder.get().record(session, ctx.identity().userId(), "PROJECT_CREATE", "PROJECT",
                    project.getId(),
                    project.getId(), null);
            return projectMap(project);
        });
    }

    /** 项目列表（分页）：系统管理员全量；其他=我加入的（mine 标记）。 */
    public Map<String, Object> list(AuthContext ctx, int page, int size) {
        int safeSize = pageSize(size);
        int safePage = Math.max(page, 1);
        int offset = (safePage - 1) * safeSize;
        boolean sysAdmin = "SYS_ADMIN".equals(ctx.identity().globalRole());
        return tx.inTx(session -> {
            ProjectMapper projects = session.getMapper(ProjectMapper.class);
            List<Project> rows;
            long total;
            List<Long> myProjectIds = new ArrayList<>();
            if (sysAdmin) {
                rows = projects.selectPage(safeSize, offset);
                total = projects.countAll();
            } else {
                long userId = ctx.identity().userId();
                for (ProjectMember m : session.getMapper(ProjectMemberMapper.class).selectByUser(userId)) {
                    myProjectIds.add(m.getProjectId());
                }
                if (myProjectIds.isEmpty()) {
                    rows = List.of();
                    total = 0;
                } else {
                    rows = projects.selectByIds(myProjectIds);
                    total = rows.size();
                }
            }
            List<Map<String, Object>> items = new ArrayList<>();
            for (Project p : rows) {
                Map<String, Object> m = projectMap(p);
                if (!sysAdmin) {
                    m.put("mine", true);
                } else {
                    ProjectMember self = session.getMapper(ProjectMemberMapper.class)
                            .selectByProjectAndUser(p.getId(), ctx.identity().userId());
                    m.put("mine", self != null);
                }
                items.add(m);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("list", items);
            data.put("total", total);
            data.put("page", safePage);
            data.put("size", safeSize);
            return data;
        });
    }

    /** 项目设置（名称/描述/访客下载开关）：项目管理员或系统管理员。 */
    public Map<String, Object> updateSettings(AuthContext ctx, long projectId,
                                            String name, String description,
                                            Integer guestDownloadEnabled) {
        requireProjectAdmin(ctx, projectId);
        if (name == null || name.isBlank()) {
            throw new ProjectException(ERR_BAD_REQUEST, "项目名称必填");
        }
        String trimmed = name.trim();
        return tx.inTx(session -> {
            ProjectMapper projects = session.getMapper(ProjectMapper.class);
            Project project = projects.selectById(projectId);
            if (project == null) {
                throw new ProjectException(ERR_PROJECT_NOT_FOUND, "项目不存在");
            }
            Project same = projects.selectByName(trimmed);
            if (same != null && same.getId() != projectId) {
                throw new ProjectException(ERR_NAME_TAKEN, "项目名已被占用");
            }
            Project upd = new Project();
            upd.setId(projectId);
            upd.setName(trimmed);
            upd.setDescription(description == null ? null : description.trim());
            upd.setGuestDownloadEnabled(guestDownloadEnabled == null ? 0 : guestDownloadEnabled);
            projects.updateSettings(upd);
            auditRecorder.get().record(session, ctx.identity().userId(), "PROJECT_UPDATE", "PROJECT",
                    projectId, projectId, null);
            return projectMap(projects.selectById(projectId));
        });
    }

    /** 归档（状态翻转；归档不释放名称；回退条件见 02 F2.1）。 */
    public void archive(AuthContext ctx, long projectId) {
        requireProjectAdmin(ctx, projectId);
        tx.inTxVoid(session -> {
            Project project = session.getMapper(ProjectMapper.class).selectById(projectId);
            if (project == null) {
                throw new ProjectException(ERR_PROJECT_NOT_FOUND, "项目不存在");
            }
            if (!"ACTIVE".equals(project.getStatus())) {
                throw new ProjectException(ERR_BUSINESS, "项目已归档（归档不释放名称，不可重复归档）");
            }
            session.getMapper(ProjectMapper.class).markArchived(projectId, "ARCHIVED");
            auditRecorder.get().record(session, ctx.identity().userId(), "PROJECT_ARCHIVE", "PROJECT",
                    projectId, projectId, null);
        });
    }

    // ---------------- members ----------------

    /** 成员列表：项目成员可见（含 user 基本信息；禁用用户显示状态）。 */
    public List<Map<String, Object>> members(AuthContext ctx, long projectId) {
        requireMemberOrSysAdmin(ctx, projectId);
        return tx.inTx(session -> {
            if (session.getMapper(ProjectMapper.class).selectById(projectId) == null) {
                throw new ProjectException(ERR_PROJECT_NOT_FOUND, "项目不存在");
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (ProjectMember m : session.getMapper(ProjectMemberMapper.class).selectByProject(projectId)) {
                User u = session.getMapper(UserMapper.class).selectById(m.getUserId());
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("user_id", m.getUserId());
                row.put("username", u == null ? "" : u.getUsername());
                row.put("display_name", u == null || u.getDisplayName() == null ? "" : u.getDisplayName());
                row.put("role", m.getProjectRole());
                row.put("status", u == null ? "" : u.getStatus());
                out.add(row);
            }
            return out;
        });
    }

    /** 添加成员（角色赋权）：项目管理员或系统管理员；身份唯一；目标须有效用户。 */
    public void addMember(AuthContext ctx, long projectId, Long userId, String role) {
        requireProjectAdmin(ctx, projectId);
        if (userId == null || role == null || role.isBlank()) {
            throw new ProjectException(ERR_BAD_REQUEST, "userId/role 必填");
        }
        String normRole = role.trim().toUpperCase(Locale.ROOT);
        if (!PROJECT_ROLES.contains(normRole)) {
            throw new ProjectException(ERR_BAD_REQUEST, "角色须为 PROJECT_ADMIN/PROJECT_MEMBER/PROJECT_GUEST");
        }
        tx.inTxVoid(session -> {
            if (session.getMapper(ProjectMapper.class).selectById(projectId) == null) {
                throw new ProjectException(ERR_PROJECT_NOT_FOUND, "项目不存在");
            }
            User u = session.getMapper(UserMapper.class).selectById(userId);
            if (u == null) {
                throw new ProjectException(ERR_USER_NOT_FOUND, "用户不存在");
            }
            if (session.getMapper(ProjectMemberMapper.class)
                    .selectByProjectAndUser(projectId, userId) != null) {
                throw new ProjectException(ERR_BUSINESS, "该用户已是项目成员（身份唯一）");
            }
            ProjectMember m = new ProjectMember();
            m.setProjectId(projectId);
            m.setUserId(userId);
            m.setProjectRole(normRole);
            m.setCreatedBy(ctx.identity().userId());
            session.getMapper(ProjectMemberMapper.class).insert(m);
            auditRecorder.get().record(session, ctx.identity().userId(), "MEMBER_ADD", "PROJECT",
                    projectId,
                    projectId, "userId=" + userId);
        });
    }

    /** 成员角色变更：最后一名管理员不可降级（保底规则）。 */
    public void changeRole(AuthContext ctx, long projectId, long userId, String role) {
        requireProjectAdmin(ctx, projectId);
        if (role == null || role.isBlank()) {
            throw new ProjectException(ERR_BAD_REQUEST, "role 必填");
        }
        String normRole = role.trim().toUpperCase(Locale.ROOT);
        if (!PROJECT_ROLES.contains(normRole)) {
            throw new ProjectException(ERR_BAD_REQUEST, "角色须为 PROJECT_ADMIN/PROJECT_MEMBER/PROJECT_GUEST");
        }
        tx.inTxVoid(session -> {
            ProjectMemberMapper members = session.getMapper(ProjectMemberMapper.class);
            ProjectMember self = members.selectByProjectAndUser(projectId, userId);
            if (self == null) {
                throw new ProjectException(ERR_USER_NOT_FOUND, "该用户不是项目成员");
            }
            boolean demoteLastAdmin = "PROJECT_ADMIN".equals(self.getProjectRole())
                    && !"PROJECT_ADMIN".equals(normRole) && members.countAdmins(projectId) <= 1;
            if (demoteLastAdmin) {
                throw new ProjectException(ERR_BUSINESS, "项目至少保留一名管理员");
            }
            members.updateRole(projectId, userId, normRole);
            auditRecorder.get().record(session, ctx.identity().userId(), "MEMBER_ROLE", "PROJECT",
                    projectId,
                    projectId, "userId=" + userId + ",role=" + normRole);
        });
    }

    /** 移出成员：最后一名管理员不可移除（保底规则）。 */
    public void removeMember(AuthContext ctx, long projectId, long userId) {
        requireProjectAdmin(ctx, projectId);
        tx.inTxVoid(session -> {
            ProjectMemberMapper members = session.getMapper(ProjectMemberMapper.class);
            ProjectMember self = members.selectByProjectAndUser(projectId, userId);
            if (self == null) {
                throw new ProjectException(ERR_USER_NOT_FOUND, "该用户不是项目成员");
            }
            if ("PROJECT_ADMIN".equals(self.getProjectRole()) && members.countAdmins(projectId) <= 1) {
                throw new ProjectException(ERR_BUSINESS, "项目至少保留一名管理员");
            }
            members.deleteByProjectAndUser(projectId, userId);
            auditRecorder.get().record(session, ctx.identity().userId(), "MEMBER_REMOVE", "PROJECT",
                    projectId,
                    projectId, "userId=" + userId);
        });
    }

    // ---------------- 权限与工具 ----------------

    private void requireSysAdmin(AuthContext ctx) {
        try {
            authz.requireSysAdmin(ctx);
        } catch (ProjectAuthz.AuthException ex) {
            throw new ProjectException(ex.code(), ex.getMessage());
        }
    }

    private void requireProjectAdmin(AuthContext ctx, long projectId) {
        try {
            authz.requireProjectAdmin(ctx, projectId);
        } catch (ProjectAuthz.AuthException ex) {
            throw new ProjectException(ex.code(), ex.getMessage());
        }
    }

    private void requireMemberOrSysAdmin(AuthContext ctx, long projectId) {
        try {
            authz.requireMemberOrSysAdmin(ctx, projectId);
        } catch (ProjectAuthz.AuthException ex) {
            throw new ProjectException(ex.code(), ex.getMessage());
        }
    }

    private int pageSize(int size) {
        if (size <= 0) {
            return defaultPageSize;
        }
        return Math.min(size, 200);
    }

    private static Map<String, Object> projectMap(Project p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.getId());
        m.put("name", p.getName());
        m.put("description", p.getDescription() == null ? "" : p.getDescription());
        m.put("status", p.getStatus());
        m.put("guest_download_enabled", p.getGuestDownloadEnabled());
        m.put("created_by", p.getCreatedBy());
        return m;
    }
}