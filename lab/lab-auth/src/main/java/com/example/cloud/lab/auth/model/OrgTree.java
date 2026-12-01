package com.example.cloud.lab.auth.model;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 整棵组织树（缓存载体）。
 *
 * <p>为什么要包一层而不是直接缓存 {@code List<OrgNode>}：
 * 两级缓存用 fastjson 反序列化，目标类型必须是一个具体类；
 * 写成 {@code List.class} 会拿到 {@code JSONArray<JSONObject>}，
 * 还得手工再转一遍，容易在字段名上出错。包一层类，类型信息就完整了。</p>
 */
public class OrgTree implements Serializable {

    private static final long serialVersionUID = 1L;

    public List<OrgNode> nodes = new ArrayList<OrgNode>();

    public long builtAt = System.currentTimeMillis();
}
