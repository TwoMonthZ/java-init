package com.example.cloud.lab.auth.model;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * 用户记录（含所属单位名称，来自 auth_user LEFT JOIN auth_org）。
 *
 * <p>注意 {@code password} 只用于"校验"，<b>绝不出现在任何响应里</b>——
 * 控制器返回的是 {@code UserRow} 视图，不是本对象。</p>
 */
public class UserRecord implements Serializable {

    private static final long serialVersionUID = 1L;

    public long userId;
    public String username;
    public String password;
    public String realName;
    public Long orgId;
    public String orgName;
    public String email;
    public String mobile;
    public String status;
    public int loginFailCount;
    public Date lockUntil;
    public Date lastLoginTime;
    public String lastLoginIp;
    public Date passwordUpdateTime;
    public Date createTime;

    /** 该用户的角色（列表页 / 详情页用） */
    public List<RoleView> roles = new ArrayList<RoleView>();
}
