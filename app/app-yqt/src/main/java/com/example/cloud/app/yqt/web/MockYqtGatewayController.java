package com.example.cloud.app.yqt.web;

import javax.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

/**
 * 一轻通网关的本地 Mock，让 demo 不依赖任何外网即可跑通全链路。
 *
 * <p>只需要把 {@code yqt.base-url} 指向 {@code http://localhost:8088/mock}，
 * 所有 {@code /yonbip/**} 请求都会落到这里；换真实环境时改回网关地址即可，
 * 业务代码一行都不用动。</p>
 *
 * <p>刻意模拟了三个真实行为，便于演示链路上的坑：</p>
 * <ul>
 *   <li>取 token 返回 {@code code=00000}，与业务接口的 {@code code=200} 不是一个口径</li>
 *   <li>staff/list 按 code 查不到时返回空列表（本地 EMPCODE 是登录名、对方要工号）</li>
 *   <li>同名多条时返回两条，触发"宁可不推也不推错人"的保护</li>
 * </ul>
 */
@RestController
@RequestMapping("/mock")
public class MockYqtGatewayController {

    private static final Logger logger = LoggerFactory.getLogger(MockYqtGatewayController.class);

    private final MockCallLog callLog;

    public MockYqtGatewayController(MockCallLog callLog) {
        this.callLog = callLog;
    }

    @RequestMapping(value = "/**", method = { RequestMethod.GET, RequestMethod.POST })
    public String handle(HttpServletRequest req, @RequestBody(required = false) String body) {
        String path = req.getRequestURI();
        String resp = respond(path, body);
        callLog.add(req.getMethod(), path, req.getQueryString(), body, resp);
        logger.info("[MOCK] {} {} -> {}", req.getMethod(), path, brief(resp));
        return resp;
    }

    private String respond(String path, String body) {
        // 换 token：注意成功码是 00000
        if (path.endsWith("/getAccessToken")) {
            JSONObject data = new JSONObject();
            data.put("access_token", "mock-access-token-" + System.currentTimeMillis());
            data.put("expire", 7200);
            JSONObject jo = new JSONObject();
            jo.put("code", "00000");
            jo.put("message", "成功！");
            jo.put("data", data);
            return jo.toJSONString();
        }

        // 员工列表：按 code 查不到（本地 EMPCODE 对不上对方工号），按 name 才命中
        if (path.contains("/digitalModel/staff/list")) {
            return staffList(body);
        }

        // 标已读：返回体没有 data，判定逻辑走"外层 200 即成功"
        if (path.contains("/patch/work_notify/read") || path.contains("/patch/alarm_notify/read")) {
            return ok(null);
        }

        // 待办 / 通知 / 预警 / 我发起的：统一按消息中心口径返回 data.flag=0
        if (path.contains("/todo/push") || path.contains("/work/notify/push")
                || path.contains("/alarm/notify/push") || path.contains("/initiate/push")) {
            return ok(flag(0L));
        }

        return ok(null);
    }

    private String staffList(String body) {
        JSONObject req = JSON.parseObject(body == null ? "{}" : body);
        JSONArray records = new JSONArray();

        String code = req.getString("code");
        String name = req.getString("name");
        String email = req.getString("email");

        if (code != null) {
            // 只有 6 位纯数字才当成工号命中；hequn 这类登录名一律查不到
            if (code.matches("\\d{6}")) {
                records.add(record("guid-staff-" + code));
            }
        } else if (name != null) {
            if ("张三".equals(name)) {
                // 同名两条：调用方应放弃推送
                records.add(record("guid-zhangsan-1"));
                records.add(record("guid-zhangsan-2"));
            } else {
                records.add(record("guid-staff-" + Math.abs(name.hashCode())));
            }
        } else if (email != null) {
            // ghost 开头的邮箱查不到，用来演示"账号映射失败不缓存、下次重试"
            if (!email.startsWith("ghost")) {
                records.add(record("guid-mail-" + Math.abs(email.hashCode())));
            }
        }

        JSONObject data = new JSONObject();
        data.put("recordList", records);
        JSONObject jo = new JSONObject();
        jo.put("code", "200");
        jo.put("message", "success");
        jo.put("data", data);
        return jo.toJSONString();
    }

    private JSONObject record(String userId) {
        JSONObject r = new JSONObject();
        r.put("user_id", userId);
        r.put("code", "106696");
        return r;
    }

    private JSONObject flag(long flag) {
        JSONObject data = new JSONObject();
        data.put("flag", flag);
        data.put("msg", flag == 0L ? "ok" : "fail");
        return data;
    }

    private String ok(JSONObject data) {
        JSONObject jo = new JSONObject();
        jo.put("code", "200");
        jo.put("message", "success");
        if (data != null) {
            jo.put("data", data);
        }
        return jo.toJSONString();
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
