package com.example.cloud.lab.auth.web;

import com.example.cloud.lab.auth.model.PermRecord;
import com.example.cloud.lab.auth.store.AuthStore;
import com.example.cloud.lab.auth.support.RequiresPerm;
import com.example.cloud.platform.common.api.ApiResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 权限清单接口（只读）。
 *
 * <p>权限数据在库里是"配置即代码"：由 {@code db/schema-mysql.sql} 的种子维护，
 * 不提供增删改接口——新增一个权限点意味着代码里多了一个 {@code @RequiresPerm}，
 * 天然应该跟着代码走 CodeReview，而不是让运维在页面上点出来。
 * 因此这里只有 GET。</p>
 */
@RestController
@RequestMapping("/auth/perms")
public class PermController {

    private final AuthStore store;

    public PermController(AuthStore store) {
        this.store = store;
    }

    @GetMapping
    @RequiresPerm({"role:list", "role:assignPerm", "user:list"})
    public ApiResult<Object> list() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (PermRecord p : store.allPerms()) {
            out.add(view(p));
        }
        return ApiResult.<Object>ok(out);
    }

    public static Map<String, Object> view(PermRecord p) {
        Map<String, Object> v = new LinkedHashMap<String, Object>();
        v.put("permId", Long.valueOf(p.permId));
        v.put("permCode", p.permCode);
        v.put("permName", p.permName);
        v.put("permType", p.permType);
        v.put("parentId", Long.valueOf(p.parentId));
        v.put("path", p.path);
        v.put("httpMethod", p.httpMethod);
        v.put("sortNo", Integer.valueOf(p.sortNo));
        return v;
    }
}
