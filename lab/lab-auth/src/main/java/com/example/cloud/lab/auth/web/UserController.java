package com.example.cloud.lab.auth.web;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.example.cloud.lab.auth.service.UserService;
import com.example.cloud.lab.auth.support.ApiException;
import com.example.cloud.lab.auth.support.AuthContext;
import com.example.cloud.lab.auth.support.RequiresPerm;
import com.example.cloud.platform.common.api.ApiResult;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

/**
 * 用户管理接口。
 *
 * <p>每个写接口都挂了 {@link RequiresPerm}：不挂的接口默认"登录即可访问"，
 * 那是权限系统最常见的漏洞来源。列表/详情只要求 {@code user:list}，
 * 但数据范围由 {@link UserService} 在 SQL 层收敛。</p>
 */
@RestController
@RequestMapping("/auth/users")
public class UserController {

    private final UserService userService;

    public UserController(UserService userService) {
        this.userService = userService;
    }

    @GetMapping
    @RequiresPerm({"user:list"})
    public ApiResult<Object> list(@RequestParam(value = "keyword", required = false) String keyword,
                                  @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
                                  @RequestParam(value = "pageSize", defaultValue = "10") int pageSize) {
        return ApiResult.<Object>ok(userService.page(keyword, pageNum, pageSize, AuthContext.user()));
    }

    @GetMapping("/{id}")
    @RequiresPerm({"user:list"})
    public ApiResult<Object> detail(@PathVariable("id") long id) {
        return ApiResult.<Object>ok(userService.detail(id, AuthContext.user()));
    }

    @PostMapping
    @RequiresPerm({"user:add"})
    public ApiResult<Object> create(@RequestBody(required = false) String body) {
        return ApiResult.<Object>ok(userService.create(parse(body), AuthContext.user()));
    }

    @PutMapping("/{id}")
    @RequiresPerm({"user:edit"})
    public ApiResult<Object> update(@PathVariable("id") long id, @RequestBody(required = false) String body) {
        return ApiResult.<Object>ok(userService.update(id, parse(body), AuthContext.user()));
    }

    @DeleteMapping("/{id}")
    @RequiresPerm({"user:delete"})
    public ApiResult<Object> delete(@PathVariable("id") long id) {
        userService.delete(id, AuthContext.user());
        return ApiResult.<Object>ok();
    }

    /** 管理员重置密码：不需要原密码，但要求 user:resetPwd 权限 */
    @PostMapping("/{id}/password")
    @RequiresPerm({"user:resetPwd"})
    public ApiResult<Object> resetPassword(@PathVariable("id") long id,
                                          @RequestBody(required = false) String body) {
        JSONObject json = parse(body);
        String pwd = json == null ? null : json.getString("newPassword");
        userService.resetPassword(id, pwd, AuthContext.user());
        return ApiResult.<Object>ok();
    }

    @PostMapping("/{id}/status")
    @RequiresPerm({"user:status"})
    public ApiResult<Object> changeStatus(@PathVariable("id") long id,
                                         @RequestBody(required = false) String body) {
        JSONObject json = parse(body);
        String status = json == null ? null : json.getString("status");
        userService.changeStatus(id, status, AuthContext.user());
        return ApiResult.<Object>ok();
    }

    @PutMapping("/{id}/roles")
    @RequiresPerm({"user:assignRole"})
    public ApiResult<Object> assignRoles(@PathVariable("id") long id,
                                        @RequestBody(required = false) String body) {
        JSONObject json = parse(body);
        userService.assignRoles(id, longList(json, "roleIds"), AuthContext.user());
        return ApiResult.<Object>ok();
    }

    // ---------------------------------------------------------------- 工具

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

    /**
     * 取 roleIds。三件事都接受：JSON 数组、逗号串、缺省（= 空列表）。
     *
     * <p>注意"缺省"与"空数组"在这里被合并处理了，因为 {@code PUT /{id}/roles}
     * 的语义就是"整体替换为我给的这个列表"，不传等于清空——这是 REST 替换语义，
     * 与 PATCH 的"没传就不改"不同。前端如果不小心漏了 roleIds 会清空角色，
     * 所以 UI 里这个动作有二次确认。</p>
     */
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
                    throw ApiException.badRequest("roleIds 里有非法数字：" + s);
                }
            }
        }
        return out;
    }
}
