package com.example.cloud.lab.auth.service;

import com.example.cloud.lab.auth.config.AuthProperties;
import com.example.cloud.lab.auth.model.OrgNode;
import com.example.cloud.lab.auth.model.PermissionSet;
import com.example.cloud.lab.auth.model.RoleView;
import com.example.cloud.lab.auth.store.AuthStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * 权限包的解析与缓存。
 *
 * <p>一个用户的权限包 = 角色列表 + 权限码集合 + 数据范围 + 可见单位集合，要连
 * 三张表（user_role → role_perm → perm）再加一次单位计算才能得出来。它被读的频率
 * 远高于被改的频率（每次登录、每次带 {@code @RequiresPerm} 的接口），所以整个对象
 * 进两级缓存，缓存名 {@code auth-user-bundle}，key 就是 userId。</p>
 *
 * <p><b>数据范围的合并规则</b>：一个人可能有多个角色，每个角色自带一个 dataScope。
 * 取"最宽"的那个（ALL &gt; ORG_TREE &gt; ORG &gt; SELF），否则"给他加了个管理员角色
 * 反而看不到更多数据"会很难解释。可见单位集合在解析时就摊平成 ID 列表，
 * 消费方（比如用户列表查询）直接拿去拼 {@code IN (...)}，
 * 不需要再理解 ORG_TREE 是什么。</p>
 *
 * <p><b>失效</b>由调用方负责（本类只提供 {@link #evict(long)} / {@link #evictAll()}），
 * 因为"谁改了什么"只有业务侧知道：改用户角色只失效一个人，改角色权限要失效所有人。
 * 具体对应关系见 {@link PermissionSet} 的类注释。</p>
 */
@Service
public class PermissionService {

    private static final Logger log = LoggerFactory.getLogger(PermissionService.class);

    /** 数据范围从宽到窄，用于多角色合并时取最宽 */
    private static final String[] SCOPE_ORDER = {"ALL", "ORG_TREE", "ORG", "SELF"};

    private final AuthStore store;
    private final OrgService orgService;
    private final AuthProperties props;

    @Autowired(required = false)
    private com.example.cloud.platform.common.cache.TwoLevelCacheManager cacheManager;

    public PermissionService(AuthStore store, OrgService orgService, AuthProperties props) {
        this.store = store;
        this.orgService = orgService;
        this.props = props;
    }

    /**
     * 取用户权限包（带两级缓存）。
     *
     * @param userId 用户ID
     * @return 永不为 null；用户不存在时返回一个"什么都没权限"的空包
     */
    public PermissionSet resolve(final long userId) {
        if (cacheManager == null) {
            return load(userId);
        }
        PermissionSet set = cacheManager.get(props.getCacheUserBundle(), String.valueOf(userId),
                PermissionSet.class, new Supplier<PermissionSet>() {
                    @Override
                    public PermissionSet get() {
                        return load(userId);
                    }
                });
        return set == null ? load(userId) : set;
    }

    /** 真查库的那条路径 */
    private PermissionSet load(long userId) {
        PermissionSet set = new PermissionSet();
        set.roles = store.rolesOfUser(userId);
        set.perms = store.permCodesOfUser(userId);

        // 多角色取最宽的数据范围
        String widest = "SELF";
        for (RoleView r : set.roles) {
            String s = r.dataScope;
            if (indexOfScope(s) >= 0 && indexOfScope(s) < indexOfScope(widest)) {
                widest = s;
            }
        }
        set.dataScope = widest;
        set.dataScopeDesc = scopeDesc(widest);

        // 把范围摊平成"可见单位ID集合"，让消费方不必理解 ORG_TREE
        List<Long> scopeIds = new ArrayList<Long>();
        boolean selfOnly = false;
        if ("ALL".equals(widest)) {
            scopeIds = orgService.allIds();
        } else if ("ORG_TREE".equals(widest) || "ORG".equals(widest)) {
            long orgId = orgIdOf(userId);
            if (orgId > 0) {
                OrgNode org = store.findOrgById(orgId);
                if (org != null) {
                    if ("ORG".equals(widest)) {
                        scopeIds.add(Long.valueOf(org.orgId));
                    } else {
                        scopeIds = orgService.subtreeIds(org.orgPath);
                    }
                }
            }
            if (scopeIds.isEmpty()) {
                // 声明了 ORG_TREE/ORG 却没有单位（脏数据）：退化成只看自己，绝不放开成全部
                selfOnly = true;
            }
        } else {
            selfOnly = true;
        }
        set.orgScopeIds = scopeIds;
        set.selfOnly = selfOnly;
        set.resolvedAt = System.currentTimeMillis();
        return set;
    }

    private long orgIdOf(long userId) {
        com.example.cloud.lab.auth.model.UserRecord u = store.findUserById(userId);
        if (u == null || u.orgId == null) {
            return -1L;
        }
        return u.orgId.longValue();
    }

    /** 判断是否有某个权限码；超管的 "*" 直接放行 */
    public boolean has(long userId, String permCode) {
        return resolve(userId).hasPerm(permCode);
    }

    /** 失效单个用户的权限包（改角色、停用账号时用） */
    public void evict(long userId) {
        if (cacheManager == null) {
            return;
        }
        try {
            cacheManager.evict(props.getCacheUserBundle(), String.valueOf(userId));
        } catch (Throwable t) {
            log.warn("[AUTH] 失效权限包失败：userId={}, 原因={}", Long.valueOf(userId), t.getMessage());
        }
    }

    /**
     * 失效所有用户的权限包（改角色权限时用）。
     *
     * <p>只清一个角色的权限会导致"持有该角色的其他在线用户"权限慢半拍，
     * 而按角色反查用户再逐个失效，代码量与出错面都不小；权限包本身 10 分钟过期，
     * 整体清空的代价可以接受，所以这里直接全清。</p>
     */
    public void evictAll() {
        if (cacheManager == null) {
            return;
        }
        try {
            cacheManager.evictAll(props.getCacheUserBundle());
        } catch (Throwable t) {
            log.warn("[AUTH] 失效全部权限包失败，原因={}", t.getMessage());
        }
    }

    private static int indexOfScope(String scope) {
        for (int i = 0; i < SCOPE_ORDER.length; i++) {
            if (SCOPE_ORDER[i].equals(scope)) {
                return i;
            }
        }
        return -1;
    }

    public static String scopeDesc(String scope) {
        if ("ALL".equals(scope)) {
            return "全部数据";
        }
        if ("ORG_TREE".equals(scope)) {
            return "本单位及下级";
        }
        if ("ORG".equals(scope)) {
            return "本单位";
        }
        return "仅本人";
    }
}
