package com.example.cloud.lab.auth.model;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 登录会话（存在 Redis 里的那个对象）。
 *
 * <p><b>会话里的 {@link #perm} 只是"登录那一刻的快照"，不是权威数据。</b>
 * 权威权限由 {@code PermissionService.resolve(userId)} 从两级缓存里取，
 * 拦截器（{@code AuthInterceptor}）每个请求都会重新 resolve 一次并覆盖这里的值。
 * 所以管理员改了角色/权限之后，下一个请求就按新权限判了，谁都不用重新登录。</p>
 *
 * <p>这个快照留着有两个用处：①Redis/DB 抖动导致 resolve 失败时降级用它，
 * 比直接 500 好；②登录响应里要回显一份给前端做按钮显隐。</p>
 *
 * <p><b>什么样的变更才真的踢会话</b>：只有"凭证失效"类——改密码、重置密码、停用账号、删除用户。
 * "权限变化"类（换角色、改角色权限）一律只失效权限包、不踢会话。</p>
 */
public class SessionUser implements Serializable {

    private static final long serialVersionUID = 1L;

    public long userId;
    public String username;
    public String realName;
    public Long orgId;
    public String orgName;
    public String email;
    public String mobile;
    public String status;

    /** 权限包快照 */
    public PermissionSet perm = new PermissionSet();

    /** 会话到期时间（毫秒时间戳） */
    public long expireAt;

    /** 便于前端/日志用的角色编码列表 */
    public List<String> roleCodes() {
        List<String> codes = new ArrayList<String>();
        if (perm != null && perm.roles != null) {
            for (RoleView r : perm.roles) {
                codes.add(r.roleCode);
            }
        }
        return codes;
    }
}
