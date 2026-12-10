package com.hermitix.api;

import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.AssetMapper;
import com.hermitix.domain.mapper.AssetTagMapper;
import com.hermitix.domain.mapper.CategoryMapper;
import com.hermitix.domain.mapper.ProjectMapper;
import com.hermitix.domain.mapper.ProjectMemberMapper;
import com.hermitix.domain.mapper.TagMapper;
import com.hermitix.domain.model.Category;
import com.hermitix.domain.model.Tag;
import com.hermitix.net.AuthContext;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 目录/标签领域服务（TASK-016，M3 F3.6；20 §5.3 七端点）。
 *
 * <p>不变量：目录名同项目同父唯一（uk_category；**根目录 MySQL NULL 不去重→应用层断言辅助**）；
 * 标签项目内唯一（uk_tag）；删目录/标签须无引用素材（asset/asset_tag 计数断言）；
 * 移动目录不得进入自己的子树（环检查）；目标父目录须同项目。
 *
 * <p>错误码：1006 无权限 / 3001 业务违反（引用未清/成环）/ 3004 名称占用 /
 * 4003 目录不存在 / 4007 标签不存在；2001 参数缺失。
 */
public final class CategoryTagService {

    private static final Logger LOG = LoggerFactory.getLogger(CategoryTagService.class);

    public static final String ERR_UNAUTHORIZED = "1006";
    public static final String ERR_BUSINESS = "3001";
    public static final String ERR_NAME_TAKEN = "3004";
    public static final String ERR_CATEGORY_NOT_FOUND = "4003";
    public static final String ERR_TAG_NOT_FOUND = "4007";
    public static final String ERR_BAD_REQUEST = "2001";

    public static final class CategoryTagException extends RuntimeException {
        private final String code;

        public CategoryTagException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private final TxTemplate tx;
    private final ProjectAuthz authz;
    private final Supplier<AuthService.AuditRecorder> auditRecorder;

    public CategoryTagService(TxTemplate tx, ProjectAuthz authz,
                            Supplier<AuthService.AuditRecorder> auditRecorder) {
        this.tx = tx;
        this.authz = authz;
        this.auditRecorder = auditRecorder;
    }

    // ---------------- categories ----------------

    /** 建目录（项目内；父目录须同项目；根同名应用层断言；uk 冲突 3004）。 */
    public Map<String, Object> createCategory(AuthContext ctx, long projectId,
                                            Long parentId, String name) {
        authz.requireProjectAdmin(ctx, projectId);
        if (name == null || name.isBlank()) {
            throw new CategoryTagException(ERR_BAD_REQUEST, "目录名必填");
        }
        String trimmed = name.trim();
        return tx.inTx(session -> {
            assertProjectExists(session, projectId);
            CategoryMapper categories = session.getMapper(CategoryMapper.class);
            if (parentId == null) {
                if (categories.selectRootByName(projectId, trimmed) != null) {
                    throw new CategoryTagException(ERR_NAME_TAKEN, "项目根目录下已存在同名目录");
                }
            } else {
                Category parent = categories.selectById(parentId);
                if (parent == null || parent.getProjectId() == null
                        || parent.getProjectId() != projectId) {
                    throw new CategoryTagException(ERR_CATEGORY_NOT_FOUND, "父目录不存在或不属于该项目");
                }
                if (categories.selectByParentAndName(projectId, parentId, trimmed) != null) {
                    throw new CategoryTagException(ERR_NAME_TAKEN, "同父目录下已存在同名目录");
                }
            }
            Category c = new Category();
            c.setProjectId(projectId);
            c.setParentId(parentId);
            c.setName(trimmed);
            c.setCreatedBy(ctx.identity().userId());
            categories.insert(c);
            auditRecorder.get().record(session, ctx.identity().userId(), "CATEGORY_CREATE", "PROJECT",
                    projectId, projectId, "categoryId=" + c.getId());
            return categoryMap(c);
        });
    }

    /** 目录树（按项目；children 递归组装，顺序 id）。 */
    public List<Map<String, Object>> categoryTree(AuthContext ctx, long projectId) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        return tx.inTx(session -> {
            assertProjectExists(session, projectId);
            List<Category> all = session.getMapper(CategoryMapper.class).selectByProject(projectId);
            return buildTree(all);
        });
    }

    /** 编辑/移动目录（改名+移动父；不得移入子树；目标父须同项目；uk 冲突 3004）。 */
    public Map<String, Object> updateCategory(AuthContext ctx, long projectId, long categoryId,
                                            Long parentId, String name) {
        authz.requireProjectAdmin(ctx, projectId);
        if (name == null || name.isBlank()) {
            throw new CategoryTagException(ERR_BAD_REQUEST, "目录名必填");
        }
        String trimmed = name.trim();
        return tx.inTx(session -> {
            assertProjectExists(session, projectId);
            CategoryMapper categories = session.getMapper(CategoryMapper.class);
            Category self = categories.selectById(categoryId);
            if (self == null || self.getProjectId() == null || self.getProjectId() != projectId) {
                throw new CategoryTagException(ERR_CATEGORY_NOT_FOUND, "目录不存在或不属于该项目");
            }
            if (parentId != null) {
                if (parentId == categoryId) {
                    throw new CategoryTagException(ERR_BUSINESS, "不能将目录移动到它自己下面");
                }
                Category parent = categories.selectById(parentId);
                if (parent == null || parent.getProjectId() == null || parent.getProjectId() != projectId) {
                    throw new CategoryTagException(ERR_CATEGORY_NOT_FOUND, "目标父目录不存在或不属于该项目");
                }
                if (isDescendant(session, categoryId, parentId)) {
                    throw new CategoryTagException(ERR_BUSINESS, "不能将目录移动到它自己的子树下（成环）");
                }
                if (categories.selectByParentAndName(projectId, parentId, trimmed) != null
                        && !(categories.selectByParentAndName(projectId, parentId, trimmed).getId()
                                .equals(categoryId))) {
                    throw new CategoryTagException(ERR_NAME_TAKEN, "同父目录下已存在同名目录");
                }
            } else {
                Category root = categories.selectRootByName(projectId, trimmed);
                if (root != null && !root.getId().equals(categoryId)) {
                    throw new CategoryTagException(ERR_NAME_TAKEN, "项目根目录下已存在同名目录");
                }
            }
            categories.updateParentAndName(categoryId, projectId, parentId, trimmed);
            auditRecorder.get().record(session, ctx.identity().userId(), "CATEGORY_UPDATE", "PROJECT",
                    projectId, projectId, "categoryId=" + categoryId);
            return categoryMap(categories.selectById(categoryId));
        });
    }

    /** 删目录（须无引用素材、无子目录）。 */
    public void deleteCategory(AuthContext ctx, long projectId, long categoryId) {
        authz.requireProjectAdmin(ctx, projectId);
        tx.inTxVoid(session -> {
            assertProjectExists(session, projectId);
            CategoryMapper categories = session.getMapper(CategoryMapper.class);
            Category self = categories.selectById(categoryId);
            if (self == null || self.getProjectId() == null || self.getProjectId() != projectId) {
                throw new CategoryTagException(ERR_CATEGORY_NOT_FOUND, "目录不存在或不属于该项目");
            }
            if (categories.countChildren(categoryId) > 0) {
                throw new CategoryTagException(ERR_BUSINESS, "目录下存在子目录，须先清理");
            }
            int refs = session.getMapper(AssetMapper.class).countByCategory(categoryId);
            if (refs > 0) {
                throw new CategoryTagException(ERR_BUSINESS, "目录下存在 " + refs + " 个素材引用，须先清空");
            }
            categories.deleteById(categoryId, projectId);
            auditRecorder.get().record(session, ctx.identity().userId(), "CATEGORY_DELETE", "PROJECT",
                    projectId, projectId, "categoryId=" + categoryId);
        });
    }

    // ---------------- tags ----------------

    /** 建标签（项目内唯一 uk_tag；冲突 3004）。 */
    public Map<String, Object> createTag(AuthContext ctx, long projectId, String name) {
        authz.requireProjectAdmin(ctx, projectId);
        if (name == null || name.isBlank()) {
            throw new CategoryTagException(ERR_BAD_REQUEST, "标签名必填");
        }
        String trimmed = name.trim();
        return tx.inTx(session -> {
            assertProjectExists(session, projectId);
            TagMapper tags = session.getMapper(TagMapper.class);
            if (tags.selectByName(projectId, trimmed) != null) {
                throw new CategoryTagException(ERR_NAME_TAKEN, "项目内已存在同名标签");
            }
            Tag t = new Tag();
            t.setProjectId(projectId);
            t.setName(trimmed);
            tags.insert(t);
            auditRecorder.get().record(session, ctx.identity().userId(), "TAG_CREATE", "PROJECT",
                    projectId, projectId, "tagId=" + t.getId());
            return tagMap(t);
        });
    }

    /** 项目标签列表。 */
    public List<Map<String, Object>> tagList(AuthContext ctx, long projectId) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        return tx.inTx(session -> {
            assertProjectExists(session, projectId);
            List<Map<String, Object>> out = new ArrayList<>();
            for (Tag t : session.getMapper(TagMapper.class).selectByProject(projectId)) {
                out.add(tagMap(t));
            }
            return out;
        });
    }

    /** 删标签（须无引用素材：asset_tag 计数断言）。 */
    public void deleteTag(AuthContext ctx, long projectId, long tagId) {
        authz.requireProjectAdmin(ctx, projectId);
        tx.inTxVoid(session -> {
            assertProjectExists(session, projectId);
            Tag self = session.getMapper(TagMapper.class).selectById(tagId);
            if (self == null || self.getProjectId() == null || self.getProjectId() != projectId) {
                throw new CategoryTagException(ERR_TAG_NOT_FOUND, "标签不存在或不属于该项目");
            }
            int refs = session.getMapper(AssetTagMapper.class).countByTag(tagId);
            if (refs > 0) {
                throw new CategoryTagException(ERR_BUSINESS, "标签被 " + refs + " 个素材引用，须先解除");
            }
            session.getMapper(TagMapper.class).deleteById(tagId, projectId);
            auditRecorder.get().record(session, ctx.identity().userId(), "TAG_DELETE", "PROJECT",
                    projectId, projectId, "tagId=" + tagId);
        });
    }

    // ---------------- 工具 ----------------

    private static void assertProjectExists(SqlSession session, long projectId) {
        if (session.getMapper(ProjectMapper.class).selectById(projectId) == null) {
            throw new CategoryTagException(ERR_CATEGORY_NOT_FOUND, "项目不存在");
        }
    }

    /** parentId 是否为 categoryId 的后代（成环检查）：沿 parentId 祖先上行，遇 categoryId 即成环。 */
    private static boolean isDescendant(SqlSession session, long categoryId, long parentId) {
        CategoryMapper categories = session.getMapper(CategoryMapper.class);
        Long cur = parentId;
        java.util.Set<Long> seen = new java.util.HashSet<>();
        while (cur != null && seen.add(cur)) {
            if (cur == categoryId) {
                return true;
            }
            Category c = categories.selectById(cur);
            cur = c == null ? null : c.getParentId();
        }
        return false;
    }
    private static List<Map<String, Object>> buildTree(List<Category> all) {
        Map<Long, List<Category>> byParent = new LinkedHashMap<>();
        List<Category> roots = new ArrayList<>();
        for (Category c : all) {
            if (c.getParentId() == null) {
                roots.add(c);
            } else {
                byParent.computeIfAbsent(c.getParentId(), k -> new ArrayList<>()).add(c);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Category r : roots) {
            out.add(node(r, byParent));
        }
        return out;
    }

    private static Map<String, Object> node(Category c, Map<Long, List<Category>> byParent) {
        Map<String, Object> m = categoryMap(c);
        List<Map<String, Object>> children = new ArrayList<>();
        for (Category child : byParent.getOrDefault(c.getId(), List.of())) {
            children.add(node(child, byParent));
        }
        m.put("children", children);
        return m;
    }

    private static Map<String, Object> categoryMap(Category c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.getId());
        m.put("project_id", c.getProjectId());
        m.put("parent_id", c.getParentId());
        m.put("name", c.getName());
        return m;
    }

    private static Map<String, Object> tagMap(Tag t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.getId());
        m.put("project_id", t.getProjectId());
        m.put("name", t.getName());
        return m;
    }
}