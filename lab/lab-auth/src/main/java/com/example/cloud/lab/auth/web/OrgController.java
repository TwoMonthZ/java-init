package com.example.cloud.lab.auth.web;

import com.alibaba.fastjson.JSONObject;
import com.example.cloud.lab.auth.model.OrgNode;
import com.example.cloud.lab.auth.service.OrgService;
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

import java.util.List;

/**
 * 单位（组织）接口。
 *
 * <p>{@code /auth/orgs/tree} 与 {@code /auth/orgs} 都只要求 {@code org:list}：
 * 单位树是几乎所有页面的下拉框数据源，权限要求太高会导致"有权限进页面，
 * 但选不了单位"的尴尬。</p>
 */
@RestController
@RequestMapping("/auth/orgs")
public class OrgController {

    private final OrgService orgService;

    public OrgController(OrgService orgService) {
        this.orgService = orgService;
    }

    /** 嵌套树（前端树形表格直接用） */
    @GetMapping("/tree")
    @RequiresPerm({"org:list"})
    public ApiResult<Object> tree() {
        List<OrgNode> roots = orgService.nestedTree();
        return ApiResult.<Object>ok(roots);
    }

    /** 扁平列表（下拉框 / 按 ID 找名字用） */
    @GetMapping
    @RequiresPerm({"org:list"})
    public ApiResult<Object> flat() {
        return ApiResult.<Object>ok(orgService.flat());
    }

    @PostMapping
    @RequiresPerm({"org:add"})
    public ApiResult<Object> create(@RequestBody(required = false) String body) {
        return ApiResult.<Object>ok(orgService.create(parse(body)));
    }

    @PutMapping("/{id}")
    @RequiresPerm({"org:edit"})
    public ApiResult<Object> update(@PathVariable("id") long id, @RequestBody(required = false) String body) {
        return ApiResult.<Object>ok(orgService.update(id, parse(body)));
    }

    @DeleteMapping("/{id}")
    @RequiresPerm({"org:delete"})
    public ApiResult<Object> delete(@PathVariable("id") long id) {
        orgService.delete(id);
        return ApiResult.<Object>ok();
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
}
