package com.example.cloud.lab.auth.model;

import java.io.Serializable;

/**
 * 角色视图（给前端 / 会话用的精简角色）。
 *
 * <p>字段全是 public：与工程里 {@code OrgRecord} / {@code EmployeeRecord} 等保持一致，
 * 也便于 fastjson 直接序列化进 Redis 会话、以及 Jackson 直接输出 JSON。</p>
 */
public class RoleView implements Serializable {

    private static final long serialVersionUID = 1L;

    public long roleId;
    public String roleCode;
    public String roleName;
    public String dataScope;

    public RoleView() {
    }

    public RoleView(long roleId, String roleCode, String roleName, String dataScope) {
        this.roleId = roleId;
        this.roleCode = roleCode;
        this.roleName = roleName;
        this.dataScope = dataScope;
    }
}
