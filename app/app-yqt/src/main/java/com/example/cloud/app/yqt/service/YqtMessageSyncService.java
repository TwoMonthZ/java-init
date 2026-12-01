package com.example.cloud.app.yqt.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.example.cloud.app.yqt.client.YqtApiClient;

/**
 * 一轻控股综合协同办公平台（一轻通）通知 / 预警消息同步客户端。
 *
 * <p>实现依据：《一轻控股综合协同办公平台待办集成方案 V20260730》（用友网络）。</p>
 *
 * <pre>
 * 通知消息推送  PATH_NOTIFY_PUSH   （幂等）
 * 通知消息已读  PATH_NOTIFY_READ
 * 预警消息推送  PATH_ALARM_PUSH    （幂等）
 * 预警消息已读  PATH_ALARM_READ
 * </pre>
 *
 * <p><b>与待办的关键差别：</b>通知和预警是"消息"，一轻通允许用户在其门户里直接标记已读，
 * 并会向下游回调 WORK_NOTIFY_UPDATE_WORK_NOTIFY / WORK_NOTIFY_UPDATE_ALARM_NOTIFY。
 * 因此 businessId 必须能让回调反解出我方业务主键——本类统一用
 * {@code YQT_NOTIFY:<通知实例ID>} / {@code YQT_ALARM:<通知实例ID>}，
 * 回调侧 {@link com.example.cloud.app.yqt.web.YqtCallbackController} 靠前缀区分通道、靠后段取出
 * BPS 通知实例 ID。</p>
 *
 * <p>设计约束：所有方法不抛异常，失败只留日志；调用点（BPS 通知监听器）不允许因消息同步失败而中断流程。</p>
 */
@Service
public class YqtMessageSyncService {

    private static final Logger logger = LoggerFactory.getLogger(YqtMessageSyncService.class);

    /** 业务标识前缀：通知 */
    public static final String BIZ_NOTIFY = "YQT_NOTIFY";
    /** 业务标识前缀：预警 */
    public static final String BIZ_ALARM = "YQT_ALARM";

    private final YqtApiClient api;

    public YqtMessageSyncService(YqtApiClient api) {
        this.api = api;
    }

    // ==================================================================
    // 业务标识：推送与回调共用同一套编码
    // ==================================================================

    /** 通知 businessId，例如 YQT_NOTIFY:1024 */
    public static String notifyBusinessId(long notificationId) {
        return BIZ_NOTIFY + ":" + notificationId;
    }

    /** 预警 businessId，例如 YQT_ALARM:1024 */
    public static String alarmBusinessId(long notificationId) {
        return BIZ_ALARM + ":" + notificationId;
    }

    /** 从 businessId 取 BPS 通知实例 ID；取不到返回 -1 */
    public static long parseNotificationId(String businessId) {
        if (YqtApiClient.isBlank(businessId)) {
            return -1L;
        }
        String s = businessId.trim();
        int idx = s.indexOf(':');
        String num = idx >= 0 ? s.substring(idx + 1) : s;
        int cut = num.indexOf(':');
        if (cut >= 0) {
            num = num.substring(0, cut);
        }
        try {
            return Long.parseLong(num.trim());
        } catch (Throwable t) {
            return -1L;
        }
    }

    // ==================================================================
    // 通知消息
    // ==================================================================

    /**
     * 推送通知消息（工作通知）。
     *
     * @param account    接收人本地登录账号（内部换友互通 userId）
     * @param title      标题
     * @param content    内容
     * @param businessId 业务唯一标识，取值见 {@link #notifyBusinessId(long)}
     * @param srcMsgId   幂等键，同一条通知只推一次
     * @param webUrl     PC 端打开地址（内部套竹云包装）
     * @param mobileUrl  移动端打开地址（内部套竹云包装）
     */
    public void pushNotify(String account, String title, String content, String businessId,
                           String srcMsgId, String webUrl, String mobileUrl) {
        try {
            if (!api.isOpen(YqtApiClient.K_NOTIFY_OPEN)) {
                logger.debug("[YQT] 通知消息推送未开启（NOTIFY_OPEN 非 on），跳过。businessId=" + businessId);
                return;
            }
            if (!api.checkReady("通知消息推送")) {
                return;
            }
            if (YqtApiClient.isBlank(businessId)) {
                logger.warn("[YQT] 通知消息缺少 businessId，跳过。");
                return;
            }
            String yyUserId = api.mapYyUserId(account);
            if (YqtApiClient.isBlank(yyUserId)) {
                logger.warn("[YQT] 通知消息接收人无法映射到友互通 userId，跳过。本地账号=" + account
                        + "，businessId=" + businessId);
                return;
            }
            JSONObject body = new JSONObject();
            body.put("srcMsgId", srcMsgId);
            JSONArray userIds = new JSONArray();
            userIds.add(yyUserId);
            body.put("yhtUserIds", userIds);
            body.put("title", YqtApiClient.isBlank(title) ? "通知" : title);
            body.put("content", YqtApiClient.isBlank(content) ? "待阅事项" : content);
            body.put("businessId", businessId);

            // esnData 里的 fromId 是"标记已读"的定位依据，必须与 businessId 一致。
            // 注意：方案文档把 esnData 标为"数组"，但实测接口只接受对象，传数组会返回
            //   code=310071 / messagecenter 400；不带 esnData 或传对象都能成功。
            //   2026-11-03 实测：B(不带)=200、G(对象)=200、A/C/D/E/F(各种数组)=400。
            JSONObject esn = new JSONObject();
            esn.put("fromId", businessId);
            body.put("esnData", esn);

            YqtApiClient.putIfNotBlank(body, "webUrl", api.wrapUrl(webUrl));
            YqtApiClient.putIfNotBlank(body, "url", api.wrapUrl(mobileUrl));
            putCommonKeys(body, true);

            String resp = api.post(YqtApiClient.K_NOTIFY_PUSH_URL, YqtApiClient.PATH_NOTIFY_PUSH, body.toJSONString());
            api.judge("通知消息推送", srcMsgId, resp, businessId);
        } catch (Throwable t) {
            logger.error("[YQT] 通知消息推送异常（不影响业务）：businessId=" + businessId
                    + "，原因=" + t.getMessage(), t);
        }
    }

    /** 在业务系统侧已读后，把一轻通的通知消息同步标记为已读 */
    public void markNotifyRead(String account, String businessId) {
        markRead("通知消息已读", YqtApiClient.K_NOTIFY_READ_URL, YqtApiClient.PATH_NOTIFY_READ, account, businessId);
    }

    // ==================================================================
    // 预警消息
    // ==================================================================

    /**
     * 推送预警消息。
     *
     * @param account    接收人本地登录账号
     * @param title      标题
     * @param content    内容
     * @param businessId 业务唯一标识，取值见 {@link #alarmBusinessId(long)}
     * @param srcMsgId   幂等键；同一业务重复预警（如多次催办）需带不同后缀
     * @param webUrl     PC 端打开地址
     * @param mobileUrl  移动端打开地址
     */
    public void pushAlarm(String account, String title, String content, String businessId,
                          String srcMsgId, String webUrl, String mobileUrl) {
        try {
            if (!api.isOpen(YqtApiClient.K_ALARM_OPEN)) {
                logger.debug("[YQT] 预警消息推送未开启（ALARM_OPEN 非 on），跳过。businessId=" + businessId);
                return;
            }
            if (!api.checkReady("预警消息推送")) {
                return;
            }
            if (YqtApiClient.isBlank(businessId)) {
                logger.warn("[YQT] 预警消息缺少 businessId，跳过。");
                return;
            }
            String yyUserId = api.mapYyUserId(account);
            if (YqtApiClient.isBlank(yyUserId)) {
                logger.warn("[YQT] 预警消息接收人无法映射到友互通 userId，跳过。本地账号=" + account
                        + "，businessId=" + businessId);
                return;
            }
            JSONObject body = new JSONObject();
            body.put("srcMsgId", srcMsgId);
            JSONArray userIds = new JSONArray();
            userIds.add(yyUserId);
            body.put("yhtUserIds", userIds);
            body.put("title", YqtApiClient.isBlank(title) ? "预警" : title);
            body.put("content", YqtApiClient.isBlank(content) ? "待办提醒" : content);
            body.put("businessId", businessId);

            YqtApiClient.putIfNotBlank(body, "webUrl", api.wrapUrl(webUrl));
            YqtApiClient.putIfNotBlank(body, "url", api.wrapUrl(mobileUrl));
            putCommonKeys(body, false);

            String resp = api.post(YqtApiClient.K_ALARM_PUSH_URL, YqtApiClient.PATH_ALARM_PUSH, body.toJSONString());
            api.judge("预警消息推送", srcMsgId, resp, businessId);
        } catch (Throwable t) {
            logger.error("[YQT] 预警消息推送异常（不影响业务）：businessId=" + businessId
                    + "，原因=" + t.getMessage(), t);
        }
    }

    /** 在业务系统侧处理完预警后，把一轻通的预警消息同步标记为已读 */
    public void markAlarmRead(String account, String businessId) {
        markRead("预警消息已读", YqtApiClient.K_ALARM_READ_URL, YqtApiClient.PATH_ALARM_READ, account, businessId);
    }

    // ==================================================================
    // 公共实现
    // ==================================================================

    /**
     * 标已读：一轻通要求 userId + appId + businessId 三个条件，缺一不可。
     * 其中 appId 必须与推送时一致，否则定位不到消息。
     */
    private void markRead(String actionName, String urlKey, String defaultPath,
                          String account, String businessId) {
        try {
            if (YqtApiClient.isBlank(businessId)) {
                logger.warn("[YQT] " + actionName + " 缺少 businessId，跳过。");
                return;
            }
            String yyUserId = api.mapYyUserId(account);
            if (YqtApiClient.isBlank(yyUserId)) {
                logger.warn("[YQT] " + actionName + " 接收人无法映射到友互通 userId，跳过。本地账号=" + account
                        + "，businessId=" + businessId);
                return;
            }
            if (!api.checkReady(actionName)) {
                return;
            }
            String appId = api.dict(YqtApiClient.K_APP_ID);
            JSONObject body = new JSONObject();
            body.put("userId", yyUserId);
            body.put("appId", appId.trim());
            body.put("businessId", businessId);

            String resp = api.post(urlKey, defaultPath, body.toJSONString());
            api.judge(actionName, businessId, resp, businessId);
        } catch (Throwable t) {
            logger.error("[YQT] " + actionName + " 异常（不影响业务）：businessId=" + businessId
                    + "，原因=" + t.getMessage(), t);
        }
    }

    /**
     * 公共字段：应用 / 分类 / 领域编码，全部走配置。
     *
     * @param withLabel 通知消息支持 labelCode（web 端分类），预警消息无此字段
     */
    private void putCommonKeys(JSONObject body, boolean withLabel) {
        YqtApiClient.putIfNotBlank(body, "appId", api.dict(YqtApiClient.K_APP_ID));
        YqtApiClient.putIfNotBlank(body, "serviceCode", api.dict(YqtApiClient.K_SERVICE_CODE));
        YqtApiClient.putIfNotBlank(body, "catcode1st", api.dict(YqtApiClient.K_CATCODE_1ST));
        if (withLabel) {
            YqtApiClient.putIfNotBlank(body, "labelCode", api.dict(YqtApiClient.K_LABEL_CODE));
            YqtApiClient.putIfNotBlank(body, "tabId", api.dict(YqtApiClient.K_TAB_ID));
        }
    }

    /**
     * 通知类型过滤。
     *
     * <p>BPS 的 afterSend 可能不只覆盖“待阅”，若某类通知（如人任务通知）也应该由待办通道
     * 负责，则它的类型码应加到配置 NOTIFY_TYPE_EXCLUDE 里，避免同一件事在门户出现两条。
     * 配置留空表示不过滤。</p>
     */
    public boolean isNotifyTypeExcluded(String type) {
        String exclude = api.dict(YqtApiClient.K_NOTIFY_TYPE_EXCLUDE);
        if (YqtApiClient.isBlank(exclude) || YqtApiClient.isBlank(type)) {
            return false;
        }
        String[] arr = exclude.split(",");
        for (int i = 0; i < arr.length; i++) {
            if (type.trim().equalsIgnoreCase(arr[i].trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 通知/预警正文统一口径：单号 + 流程 + 环节。
     * 与待办正文保持同样的信息密度，便于用户在一轻通列表里直接分辨单据。
     */
    public static String buildContent(String docNumber, String processName, String activityName) {
        StringBuilder sb = new StringBuilder();
        if (!YqtApiClient.isBlank(docNumber)) {
            sb.append("单号：").append(docNumber);
        }
        if (!YqtApiClient.isBlank(processName)) {
            if (sb.length() > 0) {
                sb.append("，");
            }
            sb.append("流程：").append(processName);
        }
        if (!YqtApiClient.isBlank(activityName)) {
            if (sb.length() > 0) {
                sb.append("，");
            }
            sb.append("环节：").append(activityName);
        }
        return sb.length() == 0 ? "待阅事项" : sb.toString();
    }
}
