package com.example.cloud.lab.auth.web;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.example.cloud.lab.auth.service.RoleService;
import com.example.cloud.lab.auth.support.ApiException;
import com.example.cloud.lab.auth.support.RequiresPerm;
import com.example.cloud.platform.common.api.ApiResult;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

/**
 * 角色与权限分配接口。
 *
 * <p>{@code /auth/roles} 列表要求 {@code role:list}，但"给角色分配权限"
 * 要求独立的 {@code role:assignPerm}——这两件事的风险完全不同：
 * 前者只是看，后者能改变所有人的能力边界。</p>
 */
@RestController
@RequestMapping("/auth/roles")
public class RoleController {

    private final RoleService roleService;

    public RoleController(RoleService roleService) {
        this.roleService = roleService;
    }

    @GetMapping
    @RequiresPerm({"role:list"})
    public ApiResult<Object> list() {
        return ApiResult.<Object>ok(roleService.list());
    }

    @GetMapping("/{id}")
    @RequiresPerm({"role:list"})
    public ApiResult<Object> detail(@PathVariable("id") long id) {
        return ApiResult.<Object>ok(roleService.detail(id));
    }

    @PostMapping
    @RequiresPerm({"role:add"})
    public ApiResult<Object> create(@RequestBody(required = false) String body) {
        return ApiResult.<Object>ok(roleService.create(parse(body)));
    }

    @PutMapping("/{id}")
    @RequiresPerm({"role:edit"})
    public ApiResult<Object> update(@PathVariable("id") long id, @RequestBody(required = false) String body) {
        return ApiResult.<Object>ok(roleService.update(id, parse(body)));
    }

    @DeleteMapping("/{id}")
    @RequiresPerm({"role:delete"})
    public ApiResult<Object> delete(@PathVariable("id") long id) {
        roleService.delete(id);
        return ApiResult.<Object>ok();
    }

    @PutMapping("/{id}/perms")
    @RequiresPerm({"role:assignPerm"})
    public ApiResult<Object> assignPerms(@PathVariable("id") long id,
                                        @RequestBody(required = false) String body) {
        JSONObject json = parse(body);
        return ApiResult.<Object>ok(roleService.assignPerms(id, longList(json, "permIds")));
    }

    private static JSONObject parse(String body) {
        if (body == null || body.trim().length() == 0) {
            return new JSONObject();
        }
        try {
            return JSONObject.parseObject(body);
        } catch (Exception e) {
            throw ApiException.badRequest("请求体不是合法 JSON：" + e.getMessage());
        }
    }

    private static List<Long> longList(JSONObject json, String key) {
        List<Long> out = new ArrayList<Long>();
        if (json == null) {
            return out;
        }
        Object v = json.get(key);
        if (v == null) {
            return out;
        }
        JSONArray arr;
        if (v instanceof JSONArray) {
            arr = (JSONArray) v;
        } else if (v instanceof java.util.Collection) {
            arr = new JSONArray(new ArrayList<Object>((java.util.Collection<?>) v));
        } else {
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
                    throw ApiException.badRequest("permIds 里有非法数字：" + s);
                }
            }
        }
        return out;
    }
}
