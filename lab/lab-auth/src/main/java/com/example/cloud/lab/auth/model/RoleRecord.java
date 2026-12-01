package com.example.cloud.lab.auth.model;

import java.io.Serializable;

/**
 * 角色记录。
 *
 * <p>{@code dataScope} 是这个角色能看多少数据：
 * {@code ALL} 全部 / {@code ORG_TREE} 本单位及下级 / {@code ORG} 本单位 / {@code SELF} 仅本人。
 * 一个用户有多个角色时，取<b>最宽</b>的那个（见 {@code PermissionService}）。</p>
 */
public class RoleRecord implements Serializable {

    private static final long serialVersionUID = 1L;

    public long roleId;
    public String roleCode;
    public String roleName;
    public String dataScope;
    public String status;
    public int sortNo;
    public String remark;

    /** 该角色被授予的权限个数（列表页展示用） */
    public int permCount;

    /** 该角色被授予的权限ID（分配权限弹窗回填用） */
    public java.util.List<Long> permIds;
}
