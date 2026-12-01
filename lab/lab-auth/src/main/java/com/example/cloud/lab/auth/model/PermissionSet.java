package com.example.cloud.lab.auth.model;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 一个用户的"权限包"：角色 + 权限码 + 数据范围 + 可见单位。
 *
 * <p>这是本服务被调用最频繁、也最值得缓存的东西：每来一个请求，拦截器都要知道
 * "这个人有哪些权限码"。它由三张表关联算出来（user_role → role_perm → perm），
 * 每次都查库代价不小，所以放进两级缓存（Caffeine L1 + Redis L2），
 * 缓存名固定为 {@code auth-user-bundle}。</p>
 *
 * <p>失效时机很关键（<b>改权限必须失效缓存</b>）：
 * <ul>
 *   <li>给用户改角色 → 失效该用户的包</li>
 *   <li>给角色改权限 → 失效<b>所有拥有该角色的用户</b>的包（不是一个，是全部）</li>
 *   <li>单位结构调整 → 所有人的可见单位都可能变，直接 {@code evictAll}</li>
 * </ul>
 * 这一条是本服务最容易写错的地方：只失效当前用户，其它在线用户的权限会"慢半拍"。</p>
 */
public class PermissionSet implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 拥有的角色 */
    public List<RoleView> roles = new ArrayList<RoleView>();

    /** 权限码集合，如 user:list、org:add；超管用通配符 "*" 表示全部 */
    public List<String> perms = new ArrayList<String>();

    /** 生效的数据范围：ALL / ORG_TREE / ORG / SELF（多个角色取最宽的那个） */
    public String dataScope = "SELF";

    /** 数据范围的中文描述，前端直接展示 */
    public String dataScopeDesc = "仅本人";

    /** 可见的单位ID集合（ALL 为全部单位；SELF 为空，由 selfOnly 标识） */
    public List<Long> orgScopeIds = new ArrayList<Long>();

    /** 是否"只看自己"：true 时消费方必须再加 user_id = 当前用户 的过滤条件 */
    public boolean selfOnly = true;

    /** 解析时间（毫秒），便于排查"权限慢半拍"是不是缓存没失效 */
    public long resolvedAt = System.currentTimeMillis();

    public boolean hasPerm(String code) {
        if (code == null || code.length() == 0) {
            return true;
        }
        if (perms == null) {
            return false;
        }
        if (perms.contains("*")) {
            return true;
        }
        return perms.contains(code);
    }
}
