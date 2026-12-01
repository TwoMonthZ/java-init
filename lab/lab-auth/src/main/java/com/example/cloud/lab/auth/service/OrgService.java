package com.example.cloud.lab.auth.service;

import com.example.cloud.lab.auth.config.AuthProperties;
import com.example.cloud.lab.auth.model.OrgNode;
import com.example.cloud.lab.auth.model.OrgTree;
import com.example.cloud.lab.auth.store.AuthStore;
import com.example.cloud.lab.auth.support.ApiException;
import com.alibaba.fastjson.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 单位（组织）服务。
 *
 * <p><b>两级缓存</b>：整棵树放 {@code auth-org-tree}。单位数据的特点是"读多写极少"
 * （一次初始化，之后一年改几次），所以缓存的收益极大、失效成本极低：
 * 任何写操作后直接 {@code evictAll}，不做精细失效——精细失效要算"哪些子树受影响"，
 * 代码复杂且容易漏，而这里整棵树只有几十行数据。</p>
 *
 * <p><b>orgPath 的维护</b>是本类唯一的难点：{@code orgPath} 冗余了从根到自己的 ID 链，
 * 移动单位时要把它和整棵子树的 path/level 一起重算，否则"本单位及下级"的数据权限
 * 会算错——这种错误不会报异常，只会让某个人看到不该看的单位，属于最难发现的一类 bug。
 * 因此移动时用 {@link #recomputeSubtree} 按旧前缀整体替换，并在移动前做环检测。</p>
 */
@Service
public class OrgService {

    private static final Logger log = LoggerFactory.getLogger(OrgService.class);

    /** 缓存里整棵树只用这一个 key */
    private static final String TREE_KEY = "all";

    private final AuthStore store;
    private final AuthProperties props;

    @Autowired(required = false)
    private com.example.cloud.platform.common.cache.TwoLevelCacheManager cacheManager;

    public OrgService(AuthStore store, AuthProperties props) {
        this.store = store;
        this.props = props;
    }

    // ---------------------------------------------------------------- 读

    /** 整棵树的扁平列表（带缓存） */
    public List<OrgNode> flat() {
        return tree().nodes;
    }

    /** 缓存的树载体；缓存不可用时每次读库 */
    public OrgTree tree() {
        if (cacheManager == null) {
            return loadTree();
        }
        OrgTree t = cacheManager.get(props.getCacheOrgTree(), TREE_KEY, OrgTree.class, new Supplier<OrgTree>() {
            @Override
            public OrgTree get() {
                return loadTree();
            }
        });
        // loader 返回 null 不写缓存，但本 loader 永不为 null，这里只是防御
        return t == null ? loadTree() : t;
    }

    private OrgTree loadTree() {
        OrgTree t = new OrgTree();
        t.nodes = store.allOrgs();
        t.builtAt = System.currentTimeMillis();
        return t;
    }

    /**
     * 嵌套结构（给前端树形表格）。
     *
     * <p><b>必须先在缓存对象上做浅拷贝再挂 children</b>：{@link #flat()} 返回的
     * {@link OrgNode} 是两级缓存里持有的同一批实例（L1 Caffeine 存的就是这些引用）。
     * 早期实现直接 {@code n.children = null} 然后往缓存对象上 add 子节点，
     * 结果第一次调完本方法，缓存里的"扁平列表"就永久变成了树：
     * 之后 {@code /auth/orgs} 会返回嵌套结构（前端下拉框拿到带 children 的节点），
     * 且要等缓存过期（3600 秒）或发生写失效才恢复。</p>
     */
    public List<OrgNode> nestedTree() {
        List<OrgNode> all = flat();
        Map<Long, OrgNode> byId = new LinkedHashMap<Long, OrgNode>();
        List<OrgNode> roots = new ArrayList<OrgNode>();
        // 第一遍：全部复制成"没有 children 的新对象"，缓存里的原对象一个都不动
        for (OrgNode src : all) {
            OrgNode n = src.copyWithoutChildren();
            byId.put(Long.valueOf(n.orgId), n);
        }
        // 第二遍：在副本之间连父子关系
        for (OrgNode n : byId.values()) {
            if (n.parentId == null) {
                roots.add(n);
                continue;
            }
            OrgNode parent = byId.get(n.parentId);
            if (parent == null) {
                // 父单位被删了但子单位还在（历史脏数据）：当成根显示，别让它凭空消失
                roots.add(n);
            } else {
                parent.childrenOrEmpty().add(n);
            }
        }
        return roots;
    }

    public OrgNode byId(long orgId) {
        OrgNode n = store.findOrgById(orgId);
        if (n == null) {
            throw ApiException.notFound("单位不存在：orgId=" + orgId);
        }
        return n;
    }

    /**
     * 某单位及其全部下级的 ID 列表（数据权限用）。
     *
     * <p>用路径前缀匹配，不递归：{@code orgPath} 以 {@code .1.5.} 开头就一定是 1.5 的后代。</p>
     */
    public List<Long> subtreeIds(String orgPath) {
        List<Long> ids = new ArrayList<Long>();
        if (orgPath == null || orgPath.length() == 0) {
            return ids;
        }
        for (OrgNode n : flat()) {
            String p = n.orgPath == null ? "" : n.orgPath;
            if (p.startsWith(orgPath)) {
                ids.add(Long.valueOf(n.orgId));
            }
        }
        return ids;
    }

    public List<Long> allIds() {
        List<Long> ids = new ArrayList<Long>();
        for (OrgNode n : flat()) {
            ids.add(Long.valueOf(n.orgId));
        }
        return ids;
    }

    // ---------------------------------------------------------------- 写

    @Transactional(rollbackFor = Exception.class)
    public OrgNode create(JSONObject body) {
        String code = str(body, "orgCode");
        String name = str(body, "orgName");
        if (isBlank(code)) {
            throw ApiException.badRequest("单位编码不能为空");
        }
        if (isBlank(name)) {
            throw ApiException.badRequest("单位名称不能为空");
        }
        if (store.findOrgByCode(code) != null) {
            throw ApiException.conflict("单位编码已存在：" + code);
        }
        Long parentId = longOrNull(body, "parentId");
        OrgNode parent = null;
        if (parentId != null) {
            parent = store.findOrgById(parentId.longValue());
            if (parent == null) {
                throw ApiException.badRequest("上级单位不存在：parentId=" + parentId);
            }
        }
        OrgNode n = new OrgNode();
        n.orgCode = code;
        n.orgName = name;
        n.parentId = parentId;
        n.orgType = defaultIfBlank(str(body, "orgType"), "department");
        n.sortNo = intOr(body, "sortNo", 0);
        n.status = defaultIfBlank(str(body, "status"), "01");
        n.remark = str(body, "remark");
        n.leaderUserId = longOrNull(body, "leaderUserId");
        // 先给一个占位路径，拿到自增 ID 后再回填真实路径（路径里要包含自己的 ID）
        n.orgPath = ".";
        n.orgLevel = parent == null ? 1 : parent.orgLevel + 1;
        long id = store.insertOrg(n);
        if (id <= 0) {
            throw new ApiException(500, "新增单位失败：未取得自增主键");
        }
        String path = (parent == null ? "." : parent.orgPath) + id + ".";
        store.updateOrgPath(id, path, n.orgLevel);
        n.orgId = id;
        n.orgPath = path;
        evictTree();
        log.info("[AUTH] 新增单位：orgId={}, code={}, name={}, path={}", Long.valueOf(id), code, name, path);
        return n;
    }

    @Transactional(rollbackFor = Exception.class)
    public OrgNode update(long orgId, JSONObject body) {
        OrgNode old = byId(orgId);
        String name = str(body, "orgName");
        if (isBlank(name)) {
            throw ApiException.badRequest("单位名称不能为空");
        }
        Long newParentId = longOrNull(body, "parentId");
        boolean parentChanged = !eq(old.parentId, newParentId);

        OrgNode target = new OrgNode();
        target.orgId = orgId;
        target.orgCode = old.orgCode;
        target.orgName = name;
        target.orgType = defaultIfBlank(str(body, "orgType"), old.orgType);
        target.sortNo = intOr(body, "sortNo", old.sortNo);
        target.status = defaultIfBlank(str(body, "status"), old.status);
        target.remark = body.containsKey("remark") ? str(body, "remark") : old.remark;
        target.leaderUserId = body.containsKey("leaderUserId") ? longOrNull(body, "leaderUserId") : old.leaderUserId;

        OrgNode newParent = null;
        if (newParentId != null) {
            newParent = store.findOrgById(newParentId.longValue());
            if (newParent == null) {
                throw ApiException.badRequest("上级单位不存在：parentId=" + newParentId);
            }
            // 环检测：不能把单位挂到自己的子孙下面，否则路径会自指、树变环
            String childPath = old.orgPath == null ? "" : old.orgPath;
            String parentPath = newParent.orgPath == null ? "" : newParent.orgPath;
            if (parentPath.startsWith(childPath)) {
                throw ApiException.badRequest("不能把单位[" + old.orgName + "]移动到它自己的下级[" + newParent.orgName + "]");
            }
        }
        target.parentId = newParentId;
        target.orgPath = old.orgPath;
        target.orgLevel = old.orgLevel;
        store.updateOrg(target);

        if (parentChanged) {
            String newPath = (newParent == null ? "." : newParent.orgPath) + orgId + ".";
            int newLevel = newParent == null ? 1 : newParent.orgLevel + 1;
            int moved = recomputeSubtree(old.orgPath, newPath, newLevel);
            log.info("[AUTH] 移动单位：orgId={}, {} -> {}, 重算 {} 个节点（含自身）",
                    Long.valueOf(orgId), old.orgPath, newPath, Integer.valueOf(moved));
        }
        evictTree();
        // 单位层级变了，所有人的可见单位都可能变 -> 权限包整体失效
        evictAllBundlesWhenOrgChanged();
        return byId(orgId);
    }

    /**
     * 把 {@code oldPrefix} 开头的整棵子树的 path 前缀换成 {@code newPrefix}，并同步 level 偏移。
     *
     * @return 受影响的节点数（含自身）
     */
    private int recomputeSubtree(String oldPrefix, String newPrefix, int newSelfLevel) {
        List<OrgNode> all = store.allOrgs();
        int oldSelfLevel = -1;
        for (OrgNode n : all) {
            if (oldPrefix != null && oldPrefix.equals(n.orgPath)) {
                oldSelfLevel = n.orgLevel;
                break;
            }
        }
        if (oldSelfLevel <= 0) {
            oldSelfLevel = newSelfLevel;
        }
        int delta = newSelfLevel - oldSelfLevel;
        int touched = 0;
        for (OrgNode n : all) {
            String p = n.orgPath == null ? "" : n.orgPath;
            if (oldPrefix == null || oldPrefix.length() == 0 || !p.startsWith(oldPrefix)) {
                continue;
            }
            String suffix = p.substring(oldPrefix.length());
            String np = newPrefix + suffix;
            int nl = n.orgLevel + delta;
            store.updateOrgPath(n.orgId, np, nl);
            touched++;
        }
        return touched;
    }

    @Transactional(rollbackFor = Exception.class)
    public void delete(long orgId) {
        OrgNode n = byId(orgId);
        int children = store.countChildOrgs(orgId);
        if (children > 0) {
            throw ApiException.conflict("该单位下还有 " + children + " 个下级单位，请先处理下级");
        }
        int users = store.countUsersOfOrg(orgId);
        if (users > 0) {
            throw ApiException.conflict("该单位下还有 " + users + " 个用户，请先调整这些用户的单位");
        }
        store.deleteOrg(orgId);
        evictTree();
        evictAllBundlesWhenOrgChanged();
        log.info("[AUTH] 删除单位：orgId={}, code={}, name={}", Long.valueOf(orgId), n.orgCode, n.orgName);
    }

    // ---------------------------------------------------------------- 缓存

    public void evictTree() {
        if (cacheManager == null) {
            return;
        }
        try {
            cacheManager.evictAll(props.getCacheOrgTree());
        } catch (Throwable t) {
            log.warn("[AUTH] 失效单位树缓存失败，原因={}", t.getMessage());
        }
    }

    /**
     * 单位结构变了 -> 所有人的可见单位集合都可能变。
     *
     * <p>这里选择"整体失效"而不是"算一下谁受影响"：算受影响范围需要遍历所有用户，
     * 比直接清空缓存贵得多。权限包本来 10 分钟就会过期，清空的代价只是下一次请求多查一次库。</p>
     */
    private void evictAllBundlesWhenOrgChanged() {
        if (cacheManager == null) {
            return;
        }
        try {
            cacheManager.evictAll(props.getCacheUserBundle());
        } catch (Throwable t) {
            log.warn("[AUTH] 失效权限包缓存失败，原因={}", t.getMessage());
        }
    }

    // ---------------------------------------------------------------- 工具

    private static boolean eq(Long a, Long b) {
        if (a == null) {
            return b == null;
        }
        return a.equals(b);
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().length() == 0;
    }

    private static String defaultIfBlank(String s, String def) {
        return isBlank(s) ? def : s;
    }

    private static String str(JSONObject o, String key) {
        if (o == null) {
            return null;
        }
        Object v = o.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private static Long longOrNull(JSONObject o, String key) {
        if (o == null) {
            return null;
        }
        Object v = o.get(key);
        if (v == null) {
            return null;
        }
        if (v instanceof Number) {
            return Long.valueOf(((Number) v).longValue());
        }
        String s = String.valueOf(v).trim();
        if (s.length() == 0 || "null".equals(s)) {
            return null;
        }
        try {
            return Long.valueOf(Long.parseLong(s));
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("字段 " + key + " 不是合法数字：" + s);
        }
    }

    private static int intOr(JSONObject o, String key, int def) {
        Long v = longOrNull(o, key);
        return v == null ? def : v.intValue();
    }
}
