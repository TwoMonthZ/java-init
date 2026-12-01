package com.example.cloud.lab.auth.model;

import java.io.Serializable;

/**
 * 权限记录。
 *
 * <p>三种类型：{@code MENU} 菜单（决定左侧导航显示什么）、
 * {@code BUTTON} 按钮（决定页面上哪个按钮能点）、
 * {@code API} 接口（带 path + httpMethod，给将来做"接口级鉴权"用）。
 * 目前拦截器只按 {@code perms} 里的编码判，不做 path 匹配——
 * 因为菜单/按钮/接口三类权限码共用一套命名，按码判最直白。</p>
 */
public class PermRecord implements Serializable {

    private static final long serialVersionUID = 1L;

    public long permId;
    public String permCode;
    public String permName;
    public String permType;
    public long parentId;
    public String path;
    public String httpMethod;
    public int sortNo;
}
