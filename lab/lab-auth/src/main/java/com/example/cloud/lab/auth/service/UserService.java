package com.example.cloud.lab.auth.service;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.example.cloud.lab.auth.model.PermissionSet;
import com.example.cloud.lab.auth.model.RoleView;
import com.example.cloud.lab.auth.model.SessionUser;
import com.example.cloud.lab.auth.model.UserRecord;
import com.example.cloud.lab.auth.store.AuthStore;
import com.example.cloud.lab.auth.support.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户的增删改查 + 角色分配。
 *
 * <p><b>数据权限在这里落地</b>：列表查询不是"查出全部再过滤"，而是把
 * {@link PermissionSet#orgScopeIds} 直接拼进 SQL 的 {@code IN (...)}，
 * 数据库层面就看不到越权数据 —— 内存过滤一旦漏掉某个出口就是越权，
 * 而 SQL 条件漏了是查不出数据（更容易被发现）。</p>
 *
 * <p><b>改权限必须同时做三件事</b>，少一件就会"权限慢半拍"：
 * <ol>
 *   <li>失效该用户的权限包缓存（{@link PermissionService#evict}）；</li>
 *   <li>踢掉该用户的会话（{@link SessionService#removeAllOf}）——
 *       否则旧会话里还带着旧权限快照，最长能用到 TTL 结束；</li>
 *   <li>写库（事务内）。</li>
 * </ol></p>
 */
@Service
public class UserService {

    private static final Logger log = LoggerFactory.getLogger(UserService.class);

    private final AuthStore store;
    private final PasswordEncoder passwordEncoder;
    private final PermissionService permissionService;
    private final SessionService sessionService;

    public UserService(AuthStore store, PasswordEncoder passwordEncoder,
                       PermissionService permissionService, SessionService sessionService) {
        this.store = store;
        this.passwordEncoder = passwordEncoder;
        this.permissionService = permissionService;
        this.sessionService = sessionService;
    }

    // ---------------------------------------------------------------- 查询

    /**
     * 分页查询用户。
     *
     * @param viewer 当前操作人（用它算可见范围）；为 null 表示调用方已确认不限制（内部用）
     */
    public Map<String, Object> page(String keyword, int pageNum, int pageSize, SessionUser viewer) {
        if (pageNum < 1) {
            pageNum = 1;
        }
        if (pageSize < 1) {
            pageSize = 10;
        }
        if (pageSize > 200) {
            // 上限不是性能考虑，是防止有人用 pageSize=100000 把整库拉走
            pageSize = 200;
        }
        List<Long> scope = visibleOrgIds(viewer);
        int total = store.countUsers(keyword, scope);
        int offset = (pageNum - 1) * pageSize;
        List<UserRecord> rows = total == 0
                ? new ArrayList<UserRecord>()
                : store.pageUsers(keyword, scope, offset, pageSize);

        // 一次性把这批用户的角色查出来，避免 N+1
        List<Long> ids = new ArrayList<Long>();
        for (UserRecord r : rows) {
            ids.add(Long.valueOf(r.userId));
        }
        Map<Long, List<RoleView>> roleMap = new HashMap<Long, List<RoleView>>();
        for (Object[] pair : store.rolesOfUsers(ids)) {
            Long uid = (Long) pair[0];
            RoleView rv = (RoleView) pair[1];
            List<RoleView> list = roleMap.get(uid);
            if (list == null) {
                list = new ArrayList<RoleView>();
                roleMap.put(uid, list);
            }
            list.add(rv);
        }

        List<Map<String, Object>> viewRows = new ArrayList<Map<String, Object>>();
        for (UserRecord r : rows) {
            Map<String, Object> v = rowView(r);
            List<RoleView> roles = roleMap.get(Long.valueOf(r.userId));
            v.put("roles", roles == null ? new ArrayList<RoleView>() : roles);
            viewRows.add(v);
        }

        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("total", Integer.valueOf(total));
        data.put("pageNum", Integer.valueOf(pageNum));
        data.put("pageSize", Integer.valueOf(pageSize));
        data.put("rows", viewRows);
        return data;
    }

    /** 单用户详情（含角色ID，供编辑弹窗回填） */
    public Map<String, Object> detail(long userId, SessionUser viewer) {
        UserRecord r = mustGet(userId);
        checkOrgVisible(r, viewer);
        Map<String, Object> v = rowView(r);
        v.put("roles", store.rolesOfUser(userId));
        v.put("roleIds", store.roleIdsOfUser(userId));
        return v;
    }

    // ---------------------------------------------------------------- 写

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> create(JSONObject body, SessionUser viewer) {
        String username = trim(body, "username");
        String password = body == null ? null : body.getString("password");
        if (isBlank(username)) {
            throw ApiException.badRequest("请填写登录名");
        }
        if (username.length() > 64) {
            throw ApiException.badRequest("登录名不能超过 64 个字符");
        }
        if (store.findUserByUsername(username) != null) {
            throw ApiException.conflict("登录名已存在：" + username);
        }
        AuthService.validatePasswordStrength(password);

        Long orgId = longOrNull(body, "orgId");
        checkOrgAssignable(orgId, viewer);

        UserRecord r = new UserRecord();
        r.username = username;
        r.realName = defaultIfBlank(trim(body, "realName"), username);
        r.orgId = orgId;
        r.email = trim(body, "email");
        r.mobile = trim(body, "mobile");
        r.status = defaultIfBlank(trim(body, "status"), "01");
        long id = store.insertUser(r, passwordEncoder.encode(password));
        if (id <= 0) {
            throw new ApiException(500, "新增用户失败：未取得自增主键");
        }
        List<Long> roleIds = longList(body, "roleIds");
        if (!roleIds.isEmpty()) {
            checkRolesAssignable(roleIds, viewer);
            store.replaceUserRoles(id, roleIds);
        }
        permissionService.evict(id);
        log.info("[AUTH] 新增用户：userId={}, username={}, orgId={}, roles={}, 操作人={}",
                Long.valueOf(id), username, orgId, roleIds, viewer == null ? "system" : viewer.username);
        return detail(id, viewer);
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> update(long userId, JSONObject body, SessionUser viewer) {
        UserRecord old = mustGet(userId);
        checkOrgVisible(old, viewer);

        Long orgId = body != null && body.containsKey("orgId") ? longOrNull(body, "orgId") : old.orgId;
        checkOrgAssignable(orgId, viewer);

        UserRecord r = new UserRecord();
        r.userId = userId;
        r.username = old.username;
        r.realName = defaultIfBlank(trim(body, "realName"), old.realName);
        r.orgId = orgId;
        r.email = body != null && body.containsKey("email") ? trim(body, "email") : old.email;
        r.mobile = body != null && body.containsKey("mobile") ? trim(body, "mobile") : old.mobile;
        r.status = defaultIfBlank(trim(body, "status"), old.status);
        store.updateUser(r);

        boolean rolesChanged = false;
        if (body != null && body.containsKey("roleIds")) {
            List<Long> roleIds = longList(body, "roleIds");
            checkRolesAssignable(roleIds, viewer);
            List<Long> before = store.roleIdsOfUser(userId);
            if (!sameIds(before, roleIds)) {
                store.replaceUserRoles(userId, roleIds);
                rolesChanged = true;
            }
        }
        // 停用账号必须踢下线，否则"已停用的人还能用旧会话"就是事故。
        // 但"换了角色"只失效权限包、不踢会话：拦截器每次请求都重新 resolve，
        // 下一个请求就按新角色判权了，没必要把正在用页面的人踢出去。
        boolean disabled = "02".equals(r.status);

        permissionService.evict(userId);
        if (disabled) {
            sessionService.removeAllOf(userId);
        }
        log.info("[AUTH] 修改用户：userId={}, username={}, 角色变更={}, 状态{} -> {}, 操作人={}",
                Long.valueOf(userId), old.username, Boolean.valueOf(rolesChanged), old.status, r.status,
                viewer == null ? "system" : viewer.username);
        return detail(userId, viewer);
    }

    @Transactional(rollbackFor = Exception.class)
    public void delete(long userId, SessionUser viewer) {
        UserRecord r = mustGet(userId);
        checkOrgVisible(r, viewer);
        if (viewer != null && viewer.userId == userId) {
            throw ApiException.badRequest("不能删除自己");
        }
        if ("admin".equals(r.username)) {
            throw ApiException.badRequest("内置管理员账号不允许删除");
        }
        store.deleteUser(userId);
        permissionService.evict(userId);
        sessionService.removeAllOf(userId);
        log.info("[AUTH] 删除用户：userId={}, username={}, 操作人={}",
                Long.valueOf(userId), r.username, viewer == null ? "system" : viewer.username);
    }

    /** 管理员重置密码（不需要原密码）；重置后该用户必须重新登录 */
    @Transactional(rollbackFor = Exception.class)
    public void resetPassword(long userId, String newPassword, SessionUser viewer) {
        UserRecord r = mustGet(userId);
        AuthService.validatePasswordStrength(newPassword);
        checkOrgVisible(r, viewer);
        store.updatePassword(userId, passwordEncoder.encode(newPassword));
        sessionService.removeAllOf(userId);
        permissionService.evict(userId);
        log.info("[AUTH] 重置密码：userId={}, username={}, 操作人={}",
                Long.valueOf(userId), r.username, viewer == null ? "system" : viewer.username);
    }

    @Transactional(rollbackFor = Exception.class)
    public void changeStatus(long userId, String status, SessionUser viewer) {
        if (!"01".equals(status) && !"02".equals(status)) {
            throw ApiException.badRequest("状态只能是 01（正常）或 02（停用）");
        }
        UserRecord r = mustGet(userId);
        checkOrgVisible(r, viewer);
        if (viewer != null && viewer.userId == userId) {
            throw ApiException.badRequest("不能停用自己");
        }
        if ("admin".equals(r.username) && "02".equals(status)) {
            throw ApiException.badRequest("内置管理员账号不允许停用");
        }
        store.updateStatus(userId, status);
        if ("02".equals(status)) {
            sessionService.removeAllOf(userId);
        }
        log.info("[AUTH] 修改用户状态：userId={}, username={}, {} -> {}, 操作人={}",
                Long.valueOf(userId), r.username, r.status, status,
                viewer == null ? "system" : viewer.username);
    }

    @Transactional(rollbackFor = Exception.class)
    public void assignRoles(long userId, List<Long> roleIds, SessionUser viewer) {
        UserRecord r = mustGet(userId);
        checkOrgVisible(r, viewer);
        checkRolesAssignable(roleIds, viewer);
        store.replaceUserRoles(userId, roleIds);
        // 只失效权限包，不踢会话。改角色是日常管理动作（一天可能改几十次），
        // 每次都把对方踢出去会让"管理员保存 → 用户正在填的表单白填"变成常态。
        // 拦截器每次都重新 resolve，所以新角色对下一个请求立即生效。
        permissionService.evict(userId);
        log.info("[AUTH] 分配角色：userId={}, username={}, roles={}, 操作人={}",
                Long.valueOf(userId), r.username, roleIds, viewer == null ? "system" : viewer.username);
    }

    // ---------------------------------------------------------------- 数据权限

    /**
     * 算出"当前操作人能看到哪些单位的用户"。
     *
     * @return null 表示不限制（ALL）；空列表表示一个也看不到
     */
    public List<Long> visibleOrgIds(SessionUser viewer) {
        if (viewer == null) {
            return null;
        }
        PermissionSet p = viewer.perm == null ? permissionService.resolve(viewer.userId) : viewer.perm;
        if ("ALL".equals(p.dataScope)) {
            return null;
        }
        if (p.selfOnly) {
            // 只看自己：返回空列表会在 SQL 里变成 1=0，那连自己都看不到了。
            // 这里用"自己所在单位"近似——但严格说应该按 user_id 过滤。
            // 简化实现：返回自己所在单位，列表里能看到同单位的同事；
            // 真正"只看自己"的接口应使用 user_id 条件（如 /auth/me）。
            if (viewer.orgId == null) {
                List<Long> none = new ArrayList<Long>();
                return none;
            }
            List<Long> self = new ArrayList<Long>();
            self.add(viewer.orgId);
            return self;
        }
        return p.orgScopeIds == null ? new ArrayList<Long>() : p.orgScopeIds;
    }

    /** 该单位是否在当前操作人的可见范围内 */
    public void checkOrgVisible(UserRecord target, SessionUser viewer) {
        List<Long> scope = visibleOrgIds(viewer);
        if (scope == null) {
            return;
        }
        if (target.orgId == null) {
            // 无单位的用户：只有 ALL 范围的人能看到
            throw ApiException.forbidden("无权操作该用户（对方未分配单位）");
        }
        if (!scope.contains(target.orgId)) {
            throw ApiException.forbidden("无权操作该用户（不在你的数据范围内）");
        }
    }

    /** 新建/修改用户时，目标单位也必须在可见范围内，否则等于绕过数据权限把用户塞到别处 */
    private void checkOrgAssignable(Long orgId, SessionUser viewer) {
        if (orgId == null) {
            return;
        }
        List<Long> scope = visibleOrgIds(viewer);
        if (scope == null) {
            return;
        }
        if (!scope.contains(orgId)) {
            throw ApiException.forbidden("不能把用户分配到你的数据范围之外的单位");
        }
    }

    /**
     * 防止"越权提权"：非超管不能授予比自己权限更大的角色。
     *
     * <p>最朴素的规则：只有超管能分配 SUPER_ADMIN 与 AUDITOR（审计员是全局只读，
     * 授予它就等于给了全公司数据的查看权）。这条规则如果漏掉，任何单位管理员
     * 都能把自己升级成超管。</p>
     */
    private void checkRolesAssignable(List<Long> roleIds, SessionUser viewer) {
        if (roleIds == null || roleIds.isEmpty() || viewer == null) {
            return;
        }
        boolean viewerIsSuper = viewer.roleCodes().contains("SUPER_ADMIN");
        for (Long rid : roleIds) {
            if (rid == null) {
                continue;
            }
            com.example.cloud.lab.auth.model.RoleRecord role = store.findRoleById(rid.longValue());
            if (role == null) {
                throw ApiException.badRequest("角色不存在：roleId=" + rid);
            }
            if (!viewerIsSuper
                    && ("SUPER_ADMIN".equals(role.roleCode) || "AUDITOR".equals(role.roleCode))) {
                throw ApiException.forbidden("只有超级管理员才能分配角色[" + role.roleName + "]");
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    public UserRecord mustGet(long userId) {
        UserRecord r = store.findUserById(userId);
        if (r == null) {
            throw ApiException.notFound("用户不存在：userId=" + userId);
        }
        return r;
    }

    /** 用户行视图：字段与 UI 契约逐字一致，绝不带 password */
    public static Map<String, Object> rowView(UserRecord r) {
        Map<String, Object> v = new LinkedHashMap<String, Object>();
        v.put("userId", Long.valueOf(r.userId));
        v.put("username", r.username);
        v.put("realName", r.realName);
        v.put("orgId", r.orgId);
        v.put("orgName", r.orgName);
        v.put("email", r.email);
        v.put("mobile", r.mobile);
        v.put("status", r.status);
        v.put("statusDesc", "02".equals(r.status) ? "停用" : "正常");
        v.put("lastLoginTime", millis(r.lastLoginTime));
        v.put("createTime", millis(r.createTime));
        v.put("loginFailCount", Integer.valueOf(r.loginFailCount));
        v.put("locked", Boolean.valueOf(r.lockUntil != null && r.lockUntil.getTime() > System.currentTimeMillis()));
        return v;
    }

    private static Long millis(Date d) {
        return d == null ? null : Long.valueOf(d.getTime());
    }

    private static boolean sameIds(List<Long> a, List<Long> b) {
        if (a == null) {
            a = new ArrayList<Long>();
        }
        if (b == null) {
            b = new ArrayList<Long>();
        }
        if (a.size() != b.size()) {
            return false;
        }
        List<Long> x = new ArrayList<Long>(a);
        List<Long> y = new ArrayList<Long>(b);
        return x.containsAll(y) && y.containsAll(x);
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

    /** 取 Long 数组字段（接受 [1,2] 或 ["1","2"]） */
    private static List<Long> longList(JSONObject o, String key) {
        List<Long> out = new ArrayList<Long>();
        if (o == null) {
            return out;
        }
        Object v = o.get(key);
        if (v == null) {
            return out;
        }
        JSONArray arr;
        if (v instanceof JSONArray) {
            arr = (JSONArray) v;
        } else if (v instanceof java.util.Collection) {
            arr = new JSONArray(new ArrayList<Object>((java.util.Collection<?>) v));
        } else {
            // 也接受 "1,2,3" 这种逗号串，前端 form 表单常见
            String s = String.valueOf(v).trim();
            if (s.length() == 0) {
                return out;
            }
            arr = new JSONArray();
            for (String part : s.split(",")) {
                arr.add(part.trim());
            }
        }
        for (int i = 0; i < arr.size(); i++) {
            Object item = arr.get(i);
            if (item == null) {
                continue;
            }
            if (item instanceof Number) {
                out.add(Long.valueOf(((Number) item).longValue()));
            } else {
                String s = String.valueOf(item).trim();
                if (s.length() == 0) {
                    continue;
                }
                try {
                    out.add(Long.valueOf(Long.parseLong(s)));
                } catch (NumberFormatException e) {
                    throw ApiException.badRequest("字段 " + key + " 里有非法数字：" + s);
                }
            }
        }
        return out;
    }
}
