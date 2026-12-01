package com.example.cloud.app.yqt.web;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.example.cloud.platform.common.cache.TwoLevelCacheManager;
import com.example.cloud.app.yqt.bps.DemoBpsGateway;
import com.example.cloud.app.yqt.client.YqtApiClient;
import com.example.cloud.app.yqt.client.YqtTokenService;
import com.example.cloud.app.yqt.config.YqtProperties;
import com.example.cloud.app.yqt.service.YqtMessageSyncService;
import com.example.cloud.app.yqt.service.YqtTodoSyncService;
import com.example.cloud.app.yqt.staff.DemoEmployeeDirectory;

/**
 * 演示入口：把一轻通集成的六个动作逐个暴露成 HTTP 接口，并在页面上串成一条链路。
 *
 * <p>每个接口都走与生产完全相同的代码路径（YqtTodoSyncService / YqtMessageSyncService
 * -> YqtApiClient -> HTTP），只是把对端换成了本进程里的 /mock 网关，
 * 所以页面上看到的就是真实发出去的报文。</p>
 */
@RestController
@RequestMapping("/demo/api")
public class DemoController {

    private final YqtProperties cfg;
    private final YqtApiClient api;
    private final YqtTokenService tokenService;
    private final YqtTodoSyncService todoSync;
    private final YqtMessageSyncService messageSync;
    private final DemoBpsGateway bps;
    private final DemoEmployeeDirectory employees;
    private final MockCallLog callLog;

    @Value("${server.port:8081}")
    private int port;

    /**
     * 用户浏览器实际访问的地址（网关 8088），用来拼跳转链接。
     *
     * <p>推给一轻通的 pcUrl 是要在用户浏览器里打开的，必须是网关的公网地址；
     * 用本服务的 8081 拼出来在演示时打不开（内网端口不该暴露给终端用户）。</p>
     */
    @Value("${demo.public-base:http://localhost:8088}")
    private String publicBase;

    /**
     * 两级缓存（Caffeine L1 + Redis L2），只用于 /demo/api/cache 观测。
     *
     * <p>可以为 null：integrated.cache.enabled=false 时容器里没有这个 Bean。</p>
     */
    @Autowired(required = false)
    private TwoLevelCacheManager cacheManager;

    public DemoController(YqtProperties cfg, YqtApiClient api, YqtTokenService tokenService,
                          YqtTodoSyncService todoSync, YqtMessageSyncService messageSync,
                          DemoBpsGateway bps, DemoEmployeeDirectory employees, MockCallLog callLog) {
        this.cfg = cfg;
        this.api = api;
        this.tokenService = tokenService;
        this.todoSync = todoSync;
        this.messageSync = messageSync;
        this.bps = bps;
        this.employees = employees;
        this.callLog = callLog;
    }

    // ==================================================================
    // 状态
    // ==================================================================

    /** 配置自检 + 员工目录 + 通知状态 + 网关收到的请求 */
    @GetMapping("/state")
    public Map<String, Object> state() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("selfcheck", api.selfCheck());
        m.put("employees", employees.snapshot());
        m.put("notifications", bps.notificationSnapshot());
        m.put("processes", bps.processSnapshot());
        m.put("calls", callLog.snapshot());
        return m;
    }

    /** 痕迹文件尾部，排查"到底停在哪一步" */
    @GetMapping("/trace")
    public Map<String, Object> trace(@RequestParam(defaultValue = "60") int lines) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("file", api.tracePath());
        m.put("lines", tail(api.tracePath(), lines));
        return m;
    }

    /**
     * 两级缓存运行状态：L1(Caffeine) 命中数、L2(Redis) 命中数、回源次数。
     *
     * <p>验证缓存是否真的生效靠这个接口，而不是靠"响应变快了"这种体感。
     * 典型验证：连续两次查同一个账号映射，第二次的 l1Hits 应该 +1、loads 不变。</p>
     */
    @GetMapping("/cache")
    public Map<String, Object> cache() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        if (cacheManager == null) {
            m.put("enabled", false);
            m.put("hint", "integrated.cache.enabled=false，当前每次实时查询");
            return m;
        }
        m.put("stats", cacheManager.stats());
        return m;
    }

    // ==================================================================
    // 待办
    // ==================================================================

    /** 待办新增（对应 busitype=insertWF） */
    @PostMapping("/todo/push")
    public Map<String, Object> todoPush(@RequestParam(defaultValue = "hequn") String account,
                                        @RequestParam(defaultValue = "200001") String taskId,
                                        @RequestParam(defaultValue = "900001") String docNumber) {
        return runTodo("待办新增", YqtTodoSyncService.BUSI_INSERT, account, taskId, docNumber);
    }

    /** 转已办（对应 busitype=updataWF） */
    @PostMapping("/todo/done")
    public Map<String, Object> todoDone(@RequestParam(defaultValue = "hequn") String account,
                                        @RequestParam(defaultValue = "200001") String taskId,
                                        @RequestParam(defaultValue = "900001") String docNumber) {
        return runTodo("待办转已办", YqtTodoSyncService.BUSI_UPDATE_A, account, taskId, docNumber);
    }

    /** 待办撤回（对应 busitype=deleteWF） */
    @PostMapping("/todo/revoke")
    public Map<String, Object> todoRevoke(@RequestParam(defaultValue = "hequn") String account,
                                          @RequestParam(defaultValue = "200001") String taskId,
                                          @RequestParam(defaultValue = "900001") String docNumber) {
        return runTodo("待办撤回", YqtTodoSyncService.BUSI_DELETE, account, taskId, docNumber);
    }

    private Map<String, Object> runTodo(String label, String busitype, String account,
                                        String taskId, String docNumber) {
        int before = callLog.snapshot().size();
        todoSync.sync(busitype, payload(account, taskId, docNumber), docNumber, taskId);
        return result(label, busitype + " / 账号=" + account + " / 工作项=" + taskId + " / 单号=" + docNumber, before);
    }

    // ==================================================================
    // 通知 / 预警
    // ==================================================================

    /** 通知推送：分配一个"BPS 通知实例"，返回的 businessId 就是回调要带回来的值 */
    @PostMapping("/notify/push")
    public Map<String, Object> notifyPush(@RequestParam(defaultValue = "hequn") String account,
                                          @RequestParam(defaultValue = "0") long notificationId) {
        long id = notificationId > 0 ? notificationId : bps.newNotification();
        bps.ensureNotification(id);
        String businessId = YqtMessageSyncService.notifyBusinessId(id);
        int before = callLog.snapshot().size();
        messageSync.pushNotify(account, "待阅：投资计划审批", "单号：900002，流程：年度投资计划，环节：部门负责人审批",
                businessId, "YQT:NOTIFY:" + id, publicBase + "/portal/todo?id=" + id, null);
        Map<String, Object> r = result("通知推送", "通知实例=" + id + " / businessId=" + businessId, before);
        r.put("notificationId", id);
        r.put("businessId", businessId);
        return r;
    }

    /** 预警推送 */
    @PostMapping("/alarm/push")
    public Map<String, Object> alarmPush(@RequestParam(defaultValue = "hequn") String account,
                                         @RequestParam(defaultValue = "0") long notificationId) {
        long id = notificationId > 0 ? notificationId : bps.newNotification();
        bps.ensureNotification(id);
        String businessId = YqtMessageSyncService.alarmBusinessId(id);
        int before = callLog.snapshot().size();
        messageSync.pushAlarm(account, "预警：投资计划即将逾期", "单号：900003，流程：年度投资计划，环节：计划上报",
                businessId, "YQT:ALARM:" + id + ":" + System.currentTimeMillis(),
                publicBase + "/portal/todo?id=" + id, null);
        Map<String, Object> r = result("预警推送", "通知实例=" + id + " / businessId=" + businessId, before);
        r.put("notificationId", id);
        r.put("businessId", businessId);
        return r;
    }

    /** 业务侧已读，反向把一轻通消息标已读 */
    @PostMapping("/notify/read")
    public Map<String, Object> notifyRead(@RequestParam(defaultValue = "hequn") String account,
                                          @RequestParam long notificationId) {
        int before = callLog.snapshot().size();
        String businessId = YqtMessageSyncService.notifyBusinessId(notificationId);
        messageSync.markNotifyRead(account, businessId);
        return result("通知消息已读", "businessId=" + businessId, before);
    }

    /** 业务侧已读，反向把一轻通预警标已读 */
    @PostMapping("/alarm/read")
    public Map<String, Object> alarmRead(@RequestParam(defaultValue = "hequn") String account,
                                         @RequestParam long notificationId) {
        int before = callLog.snapshot().size();
        String businessId = YqtMessageSyncService.alarmBusinessId(notificationId);
        messageSync.markAlarmRead(account, businessId);
        return result("预警消息已读", "businessId=" + businessId + "（ALARM_READ_CONFIRM 只影响回调回写，不影响这里）", before);
    }

    // ==================================================================
    // 回调（本机自调用，走真实的 HTTP + 鉴权头）
    // ==================================================================

    /** 模拟一轻通回调：用户在门户里读了消息 */
    @PostMapping("/callback/read")
    public Map<String, Object> callbackRead(@RequestParam String businessId) {
        return callback("UpesnReadNotify", businessId);
    }

    /** 模拟一轻通回调：业务方撤回了消息 */
    @PostMapping("/callback/delete")
    public Map<String, Object> callbackDelete(@RequestParam String businessId) {
        return callback("DELETE_WORK_NOTIFY", businessId);
    }

    private Map<String, Object> callback(String actionKey, String businessId) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        try {
            JSONObject value = new JSONObject();
            value.put("businessId", businessId);
            value.put("notifyId", businessId);
            JSONObject event = new JSONObject();
            event.put("actionKey", actionKey);
            event.put("value", value.toJSONString());

            JSONObject resp = postJson("http://127.0.0.1:" + port + "/yqt/callback", event.toJSONString());
            m.put("step", "回调 " + actionKey);
            m.put("target", businessId);
            m.put("remoteResponse", resp);
            m.put("notifications", bps.notificationSnapshot());
            return m;
        } catch (Throwable t) {
            m.put("step", "回调 " + actionKey);
            m.put("error", t.getMessage());
            return m;
        }
    }

    // ==================================================================
    // 一键全链路
    // ==================================================================

    /**
     * 把整条链路跑一遍，方便肉眼确认"哪一步开始没反应"。
     *
     * <p>步骤与现场排查顺序一致：待办新增 -> 转已办 -> 撤回 -> 通知推送 -> 门户已读回调
     * -> 预警推送 -> 预警已读回调（开关关闭，不回写）-> 流程完成后再刷"我发起的"。</p>
     */
    @PostMapping("/scenario/full")
    public Map<String, Object> fullScenario() {
        reset();
        List<Map<String, Object>> steps = new ArrayList<Map<String, Object>>();
        String doc = "900001";
        String task = "200001";

        steps.add(runTodo("1. 待办新增", YqtTodoSyncService.BUSI_INSERT, "hequn", task, doc));
        steps.add(runTodo("2. 待办转已办", YqtTodoSyncService.BUSI_UPDATE_A, "hequn", task, doc));
        steps.add(runTodo("3. 待办撤回", YqtTodoSyncService.BUSI_DELETE, "hequn", task, doc));

        long notifyId = bps.newNotification();
        int before = callLog.snapshot().size();
        messageSync.pushNotify("hequn", "待阅：投资计划审批", "单号：900002，流程：年度投资计划",
                YqtMessageSyncService.notifyBusinessId(notifyId), "YQT:NOTIFY:" + notifyId,
                publicBase + "/portal/todo?id=" + notifyId, null);
        steps.add(result("4. 通知推送", "通知实例=" + notifyId, before));

        Map<String, Object> cbRead = callback("UpesnReadNotify", YqtMessageSyncService.notifyBusinessId(notifyId));
        cbRead.put("step", "5. 门户已读回调（通知）");
        steps.add(cbRead);

        long alarmId = bps.newNotification();
        before = callLog.snapshot().size();
        messageSync.pushAlarm("hequn", "预警：投资计划即将逾期", "单号：900003，流程：年度投资计划",
                YqtMessageSyncService.alarmBusinessId(alarmId), "YQT:ALARM:" + alarmId + ":" + System.currentTimeMillis(),
                publicBase + "/portal/todo?id=" + alarmId, null);
        steps.add(result("6. 预警推送", "通知实例=" + alarmId, before));

        Map<String, Object> alarmCb = callback("UpesnReadNotify", YqtMessageSyncService.alarmBusinessId(alarmId));
        alarmCb.put("step", "7. 门户已读回调（预警，ALARM_READ_CONFIRM=off 不回写）");
        steps.add(alarmCb);

        // 流程完成后再刷一次"我发起的"，状态应推 END
        bps.setProcessState(doc, 7);
        steps.add(runTodo("8. 流程完成，刷新我发起的", YqtTodoSyncService.BUSI_UPDATE_A, "hequn", task, doc));

        // 同名多条：姓名命中两条，降级用邮箱定位（邮箱唯一，仍可推送）
        steps.add(runTodo("9. 同名账号（张三）：姓名命中两条，降级邮箱定位", YqtTodoSyncService.BUSI_INSERT,
                "zhangsan", "200009", "900009"));

        // 查无此人：所有映射手段都失败，应整条跳过（且不缓存失败，下次还会重试）
        steps.add(runTodo("10. 查无此人（ghost）：应跳过且不缓存失败", YqtTodoSyncService.BUSI_INSERT,
                "ghost", "200010", "900010"));

        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("steps", steps);
        m.put("notifications", bps.notificationSnapshot());
        m.put("processes", bps.processSnapshot());
        m.put("calls", callLog.snapshot());
        return m;
    }

    // ==================================================================
    // 重置
    // ==================================================================

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        bps.reset();
        callLog.clear();
        api.clearUserCache();
        tokenService.clearCache();
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("ok", true);
        m.put("message", "已清空通知状态、网关请求记录、账号映射缓存、token 缓存");
        return m;
    }

    // ==================================================================
    // 内部
    // ==================================================================

    /**
     * 造一份与 OaProcessApiDTO 等价的报文。
     *
     * <p>pcUrl 里刻意写成 {@code &amp;}（HTML 实体），复现 OA 实际给的地址形态，
     * 用来验证 cleanUrl 有没有把它还原成 {@code &}。</p>
     */
    private String payload(String account, String taskId, String docNumber) {
        JSONObject item = new JSONObject();
        item.put("workId", docNumber);
        item.put("processId", docNumber);
        item.put("taskId", taskId);
        item.put("operatorId", account);
        item.put("createUserId", "lisi");
        item.put("title", "投资计划审批");
        item.put("task", "部门负责人审批");
        item.put("processType", "年度投资计划");
        item.put("pcUrl", publicBase + "/portal/todo?workitemID=" + taskId
                + "&amp;processDefID=PD_INVEST&amp;activityDefID=ACT_AUDIT");
        item.put("businessCreateTime", System.currentTimeMillis() - 3600L * 1000L);
        JSONArray arr = new JSONArray();
        arr.add(item);
        return arr.toJSONString();
    }

    private Map<String, Object> result(String step, String detail, int callsBefore) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("step", step);
        m.put("detail", detail);
        List<MockCallLog.Record> calls = callLog.snapshot();
        m.put("calls", calls.size() > callsBefore ? new ArrayList<MockCallLog.Record>(calls.subList(0, calls.size() - callsBefore))
                : new ArrayList<MockCallLog.Record>());
        return m;
    }

    private JSONObject postJson(String urlStr, String body) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(cfg.getConnectTimeout());
            conn.setReadTimeout(cfg.getReadTimeout());
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
            String token = cfg.getCallbackToken();
            if (YqtProperties.notBlank(token)) {
                conn.setRequestProperty("X-YQT-Token", token);
            }
            OutputStream os = conn.getOutputStream();
            try {
                os.write(body.getBytes("UTF-8"));
                os.flush();
            } finally {
                os.close();
            }
            return JSONObject.parseObject(read(conn));
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private String read(HttpURLConnection conn) throws Exception {
        int code = conn.getResponseCode();
        InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (in == null) {
            return "";
        }
        BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        try {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line);
            }
            return sb.toString();
        } finally {
            br.close();
        }
    }

    private List<String> tail(String path, int max) {
        List<String> all = new ArrayList<String>();
        if (path == null) {
            return all;
        }
        java.io.File f = new java.io.File(path);
        if (!f.exists()) {
            return all;
        }
        try {
            BufferedReader br = new BufferedReader(new InputStreamReader(
                    new java.io.FileInputStream(f), "UTF-8"));
            try {
                String line;
                while ((line = br.readLine()) != null) {
                    all.add(line);
                    if (all.size() > max * 4) {
                        all = new ArrayList<String>(all.subList(all.size() - max, all.size()));
                    }
                }
            } finally {
                br.close();
            }
        } catch (Throwable ignore) {
            // 痕迹读不到不影响演示
        }
        return all.size() > max ? new ArrayList<String>(all.subList(all.size() - max, all.size())) : all;
    }
}
