package com.example.cloud.app.yqt.web;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.example.cloud.app.yqt.bps.BpsGateway;
import com.example.cloud.app.yqt.client.YqtApiClient;
import com.example.cloud.app.yqt.service.YqtMessageSyncService;

/**
 * 一轻通消息回调入口（通知 / 预警）。
 *
 * <p>原实现是 {@code HttpServlet}（web.xml 注册 /yqt/callback），这里改成
 * Spring MVC 的 Controller，路径与处理逻辑不变。</p>
 *
 * <p>承接一轻通的两个事件：</p>
 * <pre>
 * WORK_NOTIFY_UPDATE_WORK_NOTIFY   通知消息更新
 * WORK_NOTIFY_UPDATE_ALARM_NOTIFY  预警消息更新
 * </pre>
 * <p>actionKey 语义：</p>
 * <pre>
 * UpesnReadNotify       用户在门户里把消息读了 —— 回写我方 BPS 待阅为已阅
 * DELETE_WORK_NOTIFY    业务方撤回消息        —— 回写我方 BPS 待阅为删除
 * </pre>
 *
 * <p><b>定位靠 businessId：</b>推送时本侧使用的是 {@code YQT_NOTIFY:<通知实例ID>} /
 * {@code YQT_ALARM:<通知实例ID>}（见 {@link YqtMessageSyncService}），回调里同一
 * businessId 会原样带回，据此还原 BPS 通知实例 ID，无需额外状态表。</p>
 *
 * <p><b>防回环：</b>回写 BPS 会再次触发 INotificationStateListener.afterConfirm，
 * 监听器里又去调一轻通标已读，形成无谓往返。这里用
 * {@link YqtApiClient#beginSuppress()} 标住当前线程，监听器侧据此短路。</p>
 */
@RestController
@RequestMapping("/yqt")
public class YqtCallbackController {

    private static final Logger logger = LoggerFactory.getLogger(YqtCallbackController.class);

    /** 更新为已读 */
    private static final String ACT_READ = "UpesnReadNotify";
    /** 更新为删除 */
    private static final String ACT_DELETE = "DELETE_WORK_NOTIFY";

    /** 回调鉴权头，值取配置 YQT_INTERFACE_INFO.CALLBACK_TOKEN */
    private static final String TOKEN_HEADER = "X-YQT-Token";

    private final YqtApiClient api;
    private final BpsGateway bps;

    public YqtCallbackController(YqtApiClient api, BpsGateway bps) {
        this.api = api;
        this.bps = bps;
    }

    /** 供一轻通联调时探测地址是否可达（不带业务语义，不暴露配置） */
    @GetMapping("/callback")
    public void ping(HttpServletResponse resp) throws IOException {
        write(resp, "{\"code\":\"200\",\"message\":\"yqt callback ready\"}");
    }

    @PostMapping("/callback")
    public void callback(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        req.setCharacterEncoding("UTF-8");
        String body = readBody(req);
        try {
            if (!tokenAllowed(req)) {
                logger.warn("[YQT-CB] 回调鉴权失败，已拒绝。来源=" + req.getRemoteAddr());
                write(resp, "{\"code\":\"999\",\"message\":\"鉴权失败\"}");
                return;
            }
            if (YqtApiClient.isBlank(body)) {
                logger.warn("[YQT-CB] 回调报文为空。来源=" + req.getRemoteAddr());
                write(resp, "{\"code\":\"999\",\"message\":\"报文为空\"}");
                return;
            }
            JSONObject event = JSON.parseObject(body);
            if (event == null) {
                logger.warn("[YQT-CB] 回调报文解析失败：" + YqtApiClient.brief(body));
                write(resp, "{\"code\":\"999\",\"message\":\"报文无法解析\"}");
                return;
            }
            String actionKey = event.getString("actionKey");
            JSONObject value = asObject(event.get("value"));
            String businessId = value == null ? null : value.getString("businessId");
            String eventType = eventTypeOf(businessId);

            logger.info("[YQT-CB] 收到回调。actionKey=" + actionKey + "，事件=" + eventType
                    + "，businessId=" + businessId + "，报文=" + YqtApiClient.brief(body));

            long notificationId = YqtMessageSyncService.parseNotificationId(businessId);
            if (notificationId <= 0L) {
                // 一轻通可能只回传自己的 notifyId，此时无法定位我方数据，留痕待人工核对
                logger.warn("[YQT-CB] 回调未带可识别的 businessId，无法回写 BPS 待阅。businessId=" + businessId
                        + "，actionKey=" + actionKey + "，报文=" + YqtApiClient.brief(body));
                write(resp, "{\"code\":\"200\",\"message\":\"成功（未匹配到业务数据）\"}");
                return;
            }

            boolean isAlarm = YqtMessageSyncService.BIZ_ALARM.equals(eventType);
            handle(actionKey, notificationId, isAlarm);
            write(resp, "{\"code\":\"200\",\"message\":\"成功\"}");
        } catch (Throwable t) {
            // 回调失败不能让一轻通一直重试到雪崩，返回 200 + 999，靠日志排查
            logger.error("[YQT-CB] 回调处理异常：" + t.getMessage() + "，报文=" + YqtApiClient.brief(body), t);
            write(resp, "{\"code\":\"999\",\"message\":\"处理异常\"}");
        }
    }

    // ==================================================================
    // 业务处理
    // ==================================================================

    /**
     * 把门户侧的动作回写到 BPS 待阅。
     *
     * <p>预警是否也回写待阅，取决于配置 ALARM_READ_CONFIRM：预警可能只是提醒，
     * 用户读掉提醒不等于办了事，默认不动待阅状态。</p>
     */
    private void handle(String actionKey, long notificationId, boolean isAlarm) throws Exception {
        if (ACT_READ.equals(actionKey)) {
            if (isAlarm && !api.isOpen(YqtApiClient.K_ALARM_READ_CONFIRM)) {
                logger.info("[YQT-CB] 预警已读不回写待阅（ALARM_READ_CONFIRM 非 on）。通知实例=" + notificationId);
                return;
            }
            confirm(notificationId);
            logger.info("[YQT-CB] 已回写 BPS 待阅为已阅。通知实例=" + notificationId + "，来源通道="
                    + (isAlarm ? "预警" : "通知"));
            return;
        }
        if (ACT_DELETE.equals(actionKey)) {
            if (isAlarm) {
                // 预警被撤回不代表业务流程变了，删除待阅风险大于收益
                logger.info("[YQT-CB] 预警撤回，不回写 BPS 待阅。通知实例=" + notificationId);
                return;
            }
            delete(notificationId);
            logger.info("[YQT-CB] 已回写 BPS 待阅为删除。通知实例=" + notificationId);
            return;
        }
        logger.warn("[YQT-CB] 未识别的 actionKey=" + actionKey + "，仅留痕。通知实例=" + notificationId);
    }

    private void confirm(long notificationId) throws Exception {
        api.beginSuppress();
        try {
            bps.confirmNotification(notificationId);
        } finally {
            api.endSuppress();
        }
    }

    private void delete(long notificationId) throws Exception {
        api.beginSuppress();
        try {
            bps.deleteNotification(notificationId);
        } finally {
            api.endSuppress();
        }
    }

    // ==================================================================
    // 报文与鉴权
    // ==================================================================

    /** 事件类型由 businessId 前缀判定：回调不一定回传事件编码，前缀才是我们自己写进去的 */
    private String eventTypeOf(String businessId) {
        if (YqtApiClient.isBlank(businessId)) {
            return "";
        }
        String s = businessId.trim();
        if (s.startsWith(YqtMessageSyncService.BIZ_NOTIFY)) {
            return YqtMessageSyncService.BIZ_NOTIFY;
        }
        if (s.startsWith(YqtMessageSyncService.BIZ_ALARM)) {
            return YqtMessageSyncService.BIZ_ALARM;
        }
        return "";
    }

    /**
     * 回调鉴权：一轻通方案未约定签名，用双方约定的静态令牌兜底。
     * 配置未给令牌时放行（联调期），配置后必须带对。
     */
    private boolean tokenAllowed(HttpServletRequest req) {
        String expect = api.dict(YqtApiClient.K_CALLBACK_TOKEN);
        if (YqtApiClient.isBlank(expect)) {
            return true;
        }
        String actual = req.getHeader(TOKEN_HEADER);
        if (YqtApiClient.isBlank(actual)) {
            actual = req.getParameter("token");
        }
        return expect.trim().equals(actual == null ? null : actual.trim());
    }

    /** value 既可能是 JSON 字符串（方案示例即是），也可能直接是对象，两种都兼容 */
    private JSONObject asObject(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof JSONObject) {
            return (JSONObject) value;
        }
        String text = String.valueOf(value);
        if (YqtApiClient.isBlank(text)) {
            return null;
        }
        try {
            return JSON.parseObject(text);
        } catch (Throwable t) {
            logger.warn("[YQT-CB] value 不是合法 JSON：" + YqtApiClient.brief(text));
            return null;
        }
    }

    /**
     * 读请求体。
     *
     * <p><b>为何先走字节流：</b>EOS 的拦截器链（XssFilter / CharacterFilter）可能已对
     * request 做过包装或参数解析，部分实现下 {@code getReader()} 返回空流（实测：
     * 任何 Content-Type 进来都判定为“报文为空”）。字节流能读到的概率更高，
     * 因此先试 getInputStream，读不到再回退 getReader。</p>
     */
    private String readBody(HttpServletRequest req) throws IOException {
        byte[] bytes = readAll(req.getInputStream());
        if (bytes != null && bytes.length > 0) {
            return new String(bytes, "UTF-8");
        }
        api.trace("[CB] 字节流为空，回退字符流。contentType=" + req.getContentType()
                + "，contentLength=" + req.getContentLength());
        StringBuilder sb = new StringBuilder();
        java.io.BufferedReader reader = req.getReader();
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
        } finally {
            reader.close();
        }
        return sb.toString();
    }

    /** 尽量把输入流读干净；异常或空流返回 null */
    private byte[] readAll(InputStream in) {
        if (in == null) {
            return null;
        }
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    private void write(HttpServletResponse resp, String json) throws IOException {
        resp.setStatus(HttpServletResponse.SC_OK);
        resp.setCharacterEncoding("UTF-8");
        resp.setContentType("application/json;charset=UTF-8");
        PrintWriter out = resp.getWriter();
        try {
            out.write(json);
            out.flush();
        } finally {
            out.close();
        }
    }
}
