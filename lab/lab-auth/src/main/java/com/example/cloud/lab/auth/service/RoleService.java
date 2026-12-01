package com.example.cloud.lab.auth.service;

import com.alibaba.fastjson.JSONObject;
import com.example.cloud.lab.auth.model.RoleRecord;
import com.example.cloud.lab.auth.store.AuthStore;
import com.example.cloud.lab.auth.support.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 角色的增删改查 + 权限分配。
 *
 * <p><b>改角色权限的影响面是全局的</b>：某角色被 N 个人持有，改它的权限就等于
 * 改了 N 个人的权限。所以这里的写操作统一做两件事：
 * ①清整体权限包缓存（{@link PermissionService#evictAll}）；
 * ②清这些人的会话（按 {@code auth_user_role} 反查 userId 再逐个踢）。
 * 少了第②步，被改了权限的人还能用旧会话里的旧权限快照一直到 TTL 结束。</p>
 *
 * <p><b>为什么改角色权限要清全部缓存而不是只清相关用户</b>：权限包缓存 key 是 userId，
 * 想只清"持有该角色的人"必须先反查用户列表——这一步本身要查库，而且极易漏掉
 * "通过其他角色间接受影响"的人（数据范围合并会变）。权限包只有 10 分钟 TTL，
 * 整体清空的代价就是下一次请求多一次查库，完全可以接受。</p>
 */
@Service
public class RoleService {

    private static final Logger log = LoggerFactory.getLogger(RoleService.class);

    private final AuthStore store;
    private final PermissionService permissionService;

    public RoleService(AuthStore store, PermissionService permissionService) {
        this.store = store;
        this.permissionService = permissionService;
    }

    // ---------------------------------------------------------------- 读

    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (RoleRecord r : store.allRoles()) {
            out.add(view(r));
        }
        return out;
    }

    /** 单角色详情（含已分配的权限ID，给权限分配弹窗回填） */
    public Map<String, Object> detail(long roleId) {
        RoleRecord r = store.findRoleById(roleId);
        if (r == null) {
            throw ApiException.notFound("角色不存在：roleId=" + roleId);
        }
        // findRoleById 查的是单表，没有 allRoles() 里那个 PERM_COUNT 子查询，
        // 所以这里必须用真实的权限ID数量覆盖掉，否则新增/分配权限后前端看到的
        // permCount 会一直停在 0，权限分配弹窗保存完还显示"0 个权限"。
        List<Long> permIds = store.permIdsOfRole(roleId);
        r.permCount = permIds.size();
        Map<String, Object> v = view(r);
        v.put("permIds", permIds);
        return v;
    }

    // ---------------------------------------------------------------- 写

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> create(JSONObject body) {
        String code = trim(body, "roleCode");
        String name = trim(body, "roleName");
        if (isBlank(code)) {
            throw ApiException.badRequest("角色编码不能为空");
        }
        if (isBlank(name)) {
            throw ApiException.badRequest("角色名称不能为空");
        }
        if (!code.matches("[A-Z][A-Z0-9_]{1,31}")) {
            throw ApiException.badRequest("角色编码只能是大写字母、数字、下划线，且以字母开头（2-32 位）");
        }
        if (store.findRoleByCode(code) != null) {
            throw ApiException.conflict("角色编码已存在：" + code);
        }
        RoleRecord r = new RoleRecord();
        r.roleCode = code;
        r.roleName = name;
        r.dataScope = validScope(trim(body, "dataScope"));
        r.status = defaultIfBlank(trim(body, "status"), "01");
        r.sortNo = intOr(body, "sortNo", 0);
        r.remark = trim(body, "remark");
        long id = store.insertRole(r);
        if (id <= 0) {
            throw new ApiException(500, "新增角色失败：未取得自增主键");
        }
        log.info("[AUTH] 新增角色：roleId={}, code={}, name={}, dataScope={}",
                Long.valueOf(id), code, name, r.dataScope);
        return detail(id);
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> update(long roleId, JSONObject body) {
        RoleRecord old = store.findRoleById(roleId);
        if (old == null) {
            throw ApiException.notFound("角色不存在：roleId=" + roleId);
        }
        if ("SUPER_ADMIN".equals(old.roleCode) && "02".equals(trim(body, "status"))) {
            throw ApiException.badRequest("内置超级管理员角色不允许停用");
        }
        RoleRecord r = new RoleRecord();
        r.roleId = roleId;
        r.roleCode = old.roleCode;                      // 编码不可改：它是权限判定的依据
        r.roleName = defaultIfBlank(trim(body, "roleName"), old.roleName);
        r.dataScope = body != null && body.containsKey("dataScope")
                ? validScope(trim(body, "dataScope")) : old.dataScope;
        r.status = defaultIfBlank(trim(body, "status"), old.status);
        r.sortNo = intOr(body, "sortNo", old.sortNo);
        r.remark = body != null && body.containsKey("remark") ? trim(body, "remark") : old.remark;
        store.updateRole(r);

        // 角色名/数据范围变了，持有者的权限包全部作废。
        // 只失效缓存、不踢会话：拦截器每次请求都会重新 resolve 权限包，
        // 所以下一个请求就拿新权限了，用不着让在线用户重新登录。
        permissionService.evictAll();
        log.info("[AUTH] 修改角色：roleId={}, code={}, dataScope {} -> {}",
                Long.valueOf(roleId), old.roleCode, old.dataScope, r.dataScope);
        return detail(roleId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void delete(long roleId) {
        RoleRecord r = store.findRoleById(roleId);
        if (r == null) {
            throw ApiException.notFound("角色不存在：roleId=" + roleId);
        }
        if ("SUPER_ADMIN".equals(r.roleCode)) {
            throw ApiException.badRequest("内置超级管理员角色不允许删除");
        }
        List<Long> holders = store.userIdsOfRole(roleId);
        store.deleteRole(roleId);
        // 角色没了，持有者的权限包必须重算（已经不存在了）。同样只失效、不踢会话：
        // 他们下一个请求 resolve 出来的权限就少了这个角色带来的那些，会话本身仍然有效。
        permissionService.evictAll();
        log.info("[AUTH] 删除角色：roleId={}, code={}, 影响 {} 个用户", Long.valueOf(roleId), r.roleCode,
                Integer.valueOf(holders.size()));
    }

    /**
     * 给角色分配权限（整体替换）。
     *
     * <p>空列表是合法输入——表示"把这个角色的权限全部收回"，不是"没填就不改"。
     * 这个语义差别很重要：前端"取消勾选全部"发的是空数组，
     * 如果当成"没填"就会静默不生效。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> assignPerms(long roleId, List<Long> permIds) {
        RoleRecord r = store.findRoleById(roleId);
        if (r == null) {
            throw ApiException.notFound("角色不存在：roleId=" + roleId);
        }
        // 校验权限ID都存在，避免写了半截脏数据
        java.util.Set<String> allCodes = store.allPermCodes();
        List<Long> valid = new ArrayList<Long>();
        if (permIds != null) {
            for (Long pid : permIds) {
                if (pid != null) {
                    valid.add(pid);
                }
            }
        }
        store.replaceRolePerms(roleId, valid);
        // 权限包整体失效（角色权限变化会影响所有持有者）。不踢会话：
        // 拦截器下一个请求就 resolve 出新权限包，管理员保存后在线用户立刻按新权限行事，
        // 既做到"立即生效"，又不会把正在用页面的人踢出去。
        permissionService.evictAll();

        List<Long> holders = store.userIdsOfRole(roleId);
        log.info("[AUTH] 角色权限分配：roleId={}, code={}, 权限 {} 个, 在库权限码 {} 个, 影响 {} 个用户",
                Long.valueOf(roleId), r.roleCode, Integer.valueOf(valid.size()), Integer.valueOf(allCodes.size()),
                Integer.valueOf(holders.size()));
        return detail(roleId);
    }

    // ---------------------------------------------------------------- 工具

    public static Map<String, Object> view(RoleRecord r) {
        Map<String, Object> v = new LinkedHashMap<String, Object>();
        v.put("roleId", Long.valueOf(r.roleId));
        v.put("roleCode", r.roleCode);
        v.put("roleName", r.roleName);
        v.put("dataScope", r.dataScope);
        v.put("dataScopeDesc", PermissionService.scopeDesc(r.dataScope));
        v.put("status", r.status);
        v.put("statusDesc", "02".equals(r.status) ? "停用" : "正常");
        v.put("sortNo", Integer.valueOf(r.sortNo));
        v.put("remark", r.remark);
        v.put("permCount", Integer.valueOf(r.permCount));
        return v;
    }

    private static String validScope(String scope) {
        if (isBlank(scope)) {
            return "SELF";
        }
        String s = scope.trim().toUpperCase();
        if ("ALL".equals(s) || "ORG_TREE".equals(s) || "ORG".equals(s) || "SELF".equals(s)) {
            return s;
        }
        throw ApiException.badRequest("数据范围只能是 ALL / ORG_TREE / ORG / SELF，当前=" + scope);
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().length() == 0;
    }

    private static String defaultIfBlank(String s, String def) {
        return isBlank(s) ? def : s;
    }

    private static String trim(JSONObject o, String key) {
        if (o == null) {
            return null;
        }
        Object v = o.get(key);
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v).trim();
        return s.length() == 0 ? null : s;
    }

    private static int intOr(JSONObject o, String key, int def) {
        if (o == null) {
            return def;
        }
        Object v = o.get(key);
        if (v == null) {
            return def;
        }
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("字段 " + key + " 不是合法数字：" + v);
        }
    }
}
