package com.example.cloud.lab.auth.web;

import com.example.cloud.lab.auth.service.SessionService;
import com.example.cloud.lab.auth.store.AuthStore;
import com.example.cloud.platform.common.api.ApiResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 自检接口，<b>免登录</b>。
 *
 * <p>存在的理由和 yqt 的 {@code /demo/api/state} 一样：微服务里"服务活着"和
 * "服务能干活"是两件事。这个接口一次把"表连得上、数据在、Redis 在不在"答清楚，
 * 出问题时不用挨个进容器敲命令。</p>
 *
 * <p>它也是唯一一个既不要求登录、也不要求权限的写零接口，所以只返回计数与布尔值，
 * 不返回任何用户名、单位名——避免变成未授权信息泄露的入口。</p>
 */
@RestController
@RequestMapping("/auth")
public class StateController {

    private final AuthStore store;
    private final SessionService sessionService;

    public StateController(AuthStore store, SessionService sessionService) {
        this.store = store;
        this.sessionService = sessionService;
    }

    @GetMapping("/state")
    public ApiResult<Object> state() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("service", "lab-auth");
        data.put("port", Integer.valueOf(port()));
        data.put("db", "mysql8 / integrated_cloud");
        try {
            data.put("userCount", Integer.valueOf(store.countUsers()));
            data.put("orgCount", Integer.valueOf(store.countOrgs()));
            data.put("roleCount", Integer.valueOf(store.countRoles()));
            data.put("permCount", Integer.valueOf(store.countPerms()));
            data.put("dbReady", Boolean.TRUE);
        } catch (Exception e) {
            // 不把异常的完整堆栈吐给未登录调用方，只给一句类型信息
            data.put("dbReady", Boolean.FALSE);
            data.put("dbError", e.getClass().getSimpleName() + ": " + firstLine(e.getMessage()));
        }
        data.put("redisEnabled", Boolean.valueOf(sessionService.redisEnabled()));
        data.put("localSessionCount", Integer.valueOf(sessionService.localSessionCount()));
        data.put("now", Long.valueOf(System.currentTimeMillis()));
        return ApiResult.<Object>ok(data);
    }

    @org.springframework.beans.factory.annotation.Value("${server.port:8181}")
    private int port;

    private int port() {
        return port;
    }

    private static String firstLine(String s) {
        if (s == null) {
            return "";
        }
        int idx = s.indexOf('\n');
        return idx < 0 ? s : s.substring(0, idx);
    }
}
