package com.example.cloud.app.yqt.config;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 一轻通对接配置。
 *
 * <p>对应原 EOS 项目里的数据字典 {@code YQT_INTERFACE_INFO}：字典键在这里变成
 * {@code yqt.*} 配置项，字典里"值等于键"表示未配置的怪癖由 {@link #dict(String)}
 * 统一消化，业务代码的写法保持不变（仍然按字典键取值）。</p>
 *
 * <p>默认值刻意与线上落地的口径一致：非开关项留空表示"没有配置"，
 * 开关项 false 表示关闭，超时 10s/15s。</p>
 */
@ConfigurationProperties(prefix = "yqt")
public class YqtProperties {

    // ---------------- 开关（对应字典 IS_OPEN / OA_PUSH_OFF / ...） ----------------

    /** 待办通道开关（字典 IS_OPEN） */
    private boolean todoOpen;
    /** OA 推送总闸；true 表示不再推 OA，只推一轻通（字典 OA_PUSH_OFF） */
    private boolean oaPushOff;
    /** 我发起的开关（字典 INITIATE_OPEN） */
    private boolean initiateOpen;
    /** 通知消息开关（字典 NOTIFY_OPEN） */
    private boolean notifyOpen;
    /** 预警消息开关（字典 ALARM_OPEN） */
    private boolean alarmOpen;
    /** 预警已读是否回写 BPS 待阅（字典 ALARM_READ_CONFIRM） */
    private boolean alarmReadConfirm;
    /** 不推送的通知类型码，逗号分隔（字典 NOTIFY_TYPE_EXCLUDE） */
    private String notifyTypeExclude;

    // ---------------- 连接与鉴权（字典 BASE_URL / ACCESS_TOKEN / APP_ID ...） ----------------

    /** 网关地址，如 https://host/iuap-api-gateway */
    private String baseUrl;
    /** 静态 token；与 APP_KEY+APP_SECRET 二选一 */
    private String accessToken;
    /** 应用标识，推送与标已读必须一致 */
    private String appId;
    /** 开放平台 appKey，用于动态换取 token */
    private String appKey;
    /** 开放平台 appSecret */
    private String appSecret;
    /** 取 token 的完整地址；留空由 BASE_URL 推导 */
    private String tokenUrl;

    // ---------------- 跳转地址（字典 TODO_URL_TEMPLATE / NOTIFY_URL_TEMPLATE / WRAP_TEMPLATE） ----------------

    /** 待办跳转模板，支持 {workitemId} {processInstId} {docNumber} {processDefId} {activityDefId} */
    private String todoUrlTemplate;
    /** 通知跳转模板（当前版本未在代码里使用，留给不同环境的门户地址） */
    private String notifyUrlTemplate;
    /** 竹云免登包装模板，用 {urlencode} 占位；留空则原样返回 */
    private String wrapTemplate;

    // ---------------- 账号映射（字典 STAFF_EMAIL_SUFFIX / USER_CACHE_TTL_MIN / MAP_账号） ----------------

    /** 本地账号补邮箱后缀，如 bjyq.com.cn */
    private String staffEmailSuffix;
    /** 账号映射缓存有效期（分钟），0 = 每次都实时查 */
    private int userCacheTtlMin = 720;
    /** 字典 MAP_账号 的人工映射：本地账号 -> 友互通 userId */
    private Map<String, String> userMap = new LinkedHashMap<String, String>();

    // ---------------- 业务编码（字典 SOURCE / SERVICE_CODE / CATCODE_1ST / LABEL_CODE / TAB_ID） ----------------

    /** 我发起的：来源标识 */
    private String source;
    /** 服务编码 */
    private String serviceCode;
    /** 一级分类编码 */
    private String catcode1st;
    /** 通知分类编码（预警无此字段） */
    private String labelCode;
    /** 通知页签 ID（预警无此字段） */
    private String tabId;

    // ---------------- 回调与联调（字典 CALLBACK_TOKEN / CONNECT_TIMEOUT / READ_TIMEOUT / TRACE_FILE） ----------------

    /** 回调鉴权令牌，请求头 X-YQT-Token；留空表示不校验（仅联调期） */
    private String callbackToken;
    /** 连接超时（毫秒） */
    private int connectTimeout = 10000;
    /** 读超时（毫秒） */
    private int readTimeout = 15000;
    /** 联调痕迹文件；留空则落系统临时目录，便于排查"到底有没有发出去" */
    private String traceFile;

    // ---------------- 单接口地址覆盖（字典 *_URL） ----------------

    private String todoPushUrl;
    private String todoDoneUrl;
    private String todoRevokeUrl;
    private String initiateUrl;
    private String notifyPushUrl;
    private String notifyReadUrl;
    private String alarmPushUrl;
    private String alarmReadUrl;
    private String staffListUrl;

    /**
     * 按字典键取值，语义与 EOS 的 {@code BusinessDictUtil.getDictName} 保持一致：
     * <ul>
     *   <li>键不存在、值为空、值等于键 —— 一律返回 null（视为未配置）</li>
     *   <li>{@code MAP_xxx} 走 {@link #userMap}</li>
     *   <li>开关项返回 on / off</li>
     * </ul>
     */
    public String dict(String key) {
        if (key == null || key.trim().isEmpty()) {
            return null;
        }
        String v = key.startsWith("MAP_") ? userMap.get(key.substring(4)) : dictMap().get(key);
        if (v == null || v.trim().isEmpty() || "null".equals(v.trim())) {
            return null;
        }
        // EOS 的怪癖：字典项不存在时把 key 自身当值返回，这里继续拦住
        if (key.equalsIgnoreCase(v.trim())) {
            return null;
        }
        return v;
    }

    private Map<String, String> dictMap() {
        Map<String, String> m = new LinkedHashMap<String, String>();
        m.put("IS_OPEN", onOff(todoOpen));
        m.put("OA_PUSH_OFF", onOff(oaPushOff));
        m.put("INITIATE_OPEN", onOff(initiateOpen));
        m.put("NOTIFY_OPEN", onOff(notifyOpen));
        m.put("ALARM_OPEN", onOff(alarmOpen));
        m.put("ALARM_READ_CONFIRM", onOff(alarmReadConfirm));
        m.put("NOTIFY_TYPE_EXCLUDE", notifyTypeExclude);

        m.put("BASE_URL", baseUrl);
        m.put("ACCESS_TOKEN", accessToken);
        m.put("APP_ID", appId);
        m.put("APP_KEY", appKey);
        m.put("APP_SECRET", appSecret);
        m.put("TOKEN_URL", tokenUrl);

        m.put("TODO_URL_TEMPLATE", todoUrlTemplate);
        m.put("NOTIFY_URL_TEMPLATE", notifyUrlTemplate);
        m.put("WRAP_TEMPLATE", wrapTemplate);

        m.put("STAFF_EMAIL_SUFFIX", staffEmailSuffix);
        m.put("USER_CACHE_TTL_MIN", String.valueOf(userCacheTtlMin));

        m.put("SOURCE", source);
        m.put("SERVICE_CODE", serviceCode);
        m.put("CATCODE_1ST", catcode1st);
        m.put("LABEL_CODE", labelCode);
        m.put("TAB_ID", tabId);

        m.put("CALLBACK_TOKEN", callbackToken);
        m.put("CONNECT_TIMEOUT", String.valueOf(connectTimeout));
        m.put("READ_TIMEOUT", String.valueOf(readTimeout));
        m.put("TRACE_FILE", traceFile);

        m.put("TODO_PUSH_URL", todoPushUrl);
        m.put("TODO_DONE_URL", todoDoneUrl);
        m.put("TODO_REVOKE_URL", todoRevokeUrl);
        m.put("INITIATE_URL", initiateUrl);
        m.put("NOTIFY_PUSH_URL", notifyPushUrl);
        m.put("NOTIFY_READ_URL", notifyReadUrl);
        m.put("ALARM_PUSH_URL", alarmPushUrl);
        m.put("ALARM_READ_URL", alarmReadUrl);
        m.put("STAFF_LIST_URL", staffListUrl);
        return m;
    }

    private static String onOff(boolean b) {
        return b ? "on" : "off";
    }

    public static boolean isBlank(String s) {
        return s == null || s.trim().length() == 0 || "null".equals(s.trim());
    }

    public static boolean notBlank(String s) {
        return !isBlank(s);
    }

    // ==================================================================
    // getter / setter（Spring Boot 2.x 走 setter 绑定，保留 JavaBean 风格）
    // ==================================================================

    public boolean isTodoOpen() {
        return todoOpen;
    }

    public void setTodoOpen(boolean todoOpen) {
        this.todoOpen = todoOpen;
    }

    public boolean isOaPushOff() {
        return oaPushOff;
    }

    public void setOaPushOff(boolean oaPushOff) {
        this.oaPushOff = oaPushOff;
    }

    public boolean isInitiateOpen() {
        return initiateOpen;
    }

    public void setInitiateOpen(boolean initiateOpen) {
        this.initiateOpen = initiateOpen;
    }

    public boolean isNotifyOpen() {
        return notifyOpen;
    }

    public void setNotifyOpen(boolean notifyOpen) {
        this.notifyOpen = notifyOpen;
    }

    public boolean isAlarmOpen() {
        return alarmOpen;
    }

    public void setAlarmOpen(boolean alarmOpen) {
        this.alarmOpen = alarmOpen;
    }

    public boolean isAlarmReadConfirm() {
        return alarmReadConfirm;
    }

    public void setAlarmReadConfirm(boolean alarmReadConfirm) {
        this.alarmReadConfirm = alarmReadConfirm;
    }

    public String getNotifyTypeExclude() {
        return notifyTypeExclude;
    }

    public void setNotifyTypeExclude(String notifyTypeExclude) {
        this.notifyTypeExclude = notifyTypeExclude;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getAccessToken() {
        return accessToken;
    }

    public void setAccessToken(String accessToken) {
        this.accessToken = accessToken;
    }

    public String getAppId() {
        return appId;
    }

    public void setAppId(String appId) {
        this.appId = appId;
    }

    public String getAppKey() {
        return appKey;
    }

    public void setAppKey(String appKey) {
        this.appKey = appKey;
    }

    public String getAppSecret() {
        return appSecret;
    }

    public void setAppSecret(String appSecret) {
        this.appSecret = appSecret;
    }

    public String getTokenUrl() {
        return tokenUrl;
    }

    public void setTokenUrl(String tokenUrl) {
        this.tokenUrl = tokenUrl;
    }

    public String getTodoUrlTemplate() {
        return todoUrlTemplate;
    }

    public void setTodoUrlTemplate(String todoUrlTemplate) {
        this.todoUrlTemplate = todoUrlTemplate;
    }

    public String getNotifyUrlTemplate() {
        return notifyUrlTemplate;
    }

    public void setNotifyUrlTemplate(String notifyUrlTemplate) {
        this.notifyUrlTemplate = notifyUrlTemplate;
    }

    public String getWrapTemplate() {
        return wrapTemplate;
    }

    public void setWrapTemplate(String wrapTemplate) {
        this.wrapTemplate = wrapTemplate;
    }

    public String getStaffEmailSuffix() {
        return staffEmailSuffix;
    }

    public void setStaffEmailSuffix(String staffEmailSuffix) {
        this.staffEmailSuffix = staffEmailSuffix;
    }

    public int getUserCacheTtlMin() {
        return userCacheTtlMin;
    }

    public void setUserCacheTtlMin(int userCacheTtlMin) {
        this.userCacheTtlMin = userCacheTtlMin;
    }

    public Map<String, String> getUserMap() {
        return userMap;
    }

    public void setUserMap(Map<String, String> userMap) {
        this.userMap = userMap;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public String getServiceCode() {
        return serviceCode;
    }

    public void setServiceCode(String serviceCode) {
        this.serviceCode = serviceCode;
    }

    public String getCatcode1st() {
        return catcode1st;
    }

    public void setCatcode1st(String catcode1st) {
        this.catcode1st = catcode1st;
    }

    public String getLabelCode() {
        return labelCode;
    }

    public void setLabelCode(String labelCode) {
        this.labelCode = labelCode;
    }

    public String getTabId() {
        return tabId;
    }

    public void setTabId(String tabId) {
        this.tabId = tabId;
    }

    public String getCallbackToken() {
        return callbackToken;
    }

    public void setCallbackToken(String callbackToken) {
        this.callbackToken = callbackToken;
    }

    public int getConnectTimeout() {
        return connectTimeout;
    }

    public void setConnectTimeout(int connectTimeout) {
        this.connectTimeout = connectTimeout;
    }

    public int getReadTimeout() {
        return readTimeout;
    }

    public void setReadTimeout(int readTimeout) {
        this.readTimeout = readTimeout;
    }

    public String getTraceFile() {
        return traceFile;
    }

    public void setTraceFile(String traceFile) {
        this.traceFile = traceFile;
    }

    public String getTodoPushUrl() {
        return todoPushUrl;
    }

    public void setTodoPushUrl(String todoPushUrl) {
        this.todoPushUrl = todoPushUrl;
    }

    public String getTodoDoneUrl() {
        return todoDoneUrl;
    }

    public void setTodoDoneUrl(String todoDoneUrl) {
        this.todoDoneUrl = todoDoneUrl;
    }

    public String getTodoRevokeUrl() {
        return todoRevokeUrl;
    }

    public void setTodoRevokeUrl(String todoRevokeUrl) {
        this.todoRevokeUrl = todoRevokeUrl;
    }

    public String getInitiateUrl() {
        return initiateUrl;
    }

    public void setInitiateUrl(String initiateUrl) {
        this.initiateUrl = initiateUrl;
    }

    public String getNotifyPushUrl() {
        return notifyPushUrl;
    }

    public void setNotifyPushUrl(String notifyPushUrl) {
        this.notifyPushUrl = notifyPushUrl;
    }

    public String getNotifyReadUrl() {
        return notifyReadUrl;
    }

    public void setNotifyReadUrl(String notifyReadUrl) {
        this.notifyReadUrl = notifyReadUrl;
    }

    public String getAlarmPushUrl() {
        return alarmPushUrl;
    }

    public void setAlarmPushUrl(String alarmPushUrl) {
        this.alarmPushUrl = alarmPushUrl;
    }

    public String getAlarmReadUrl() {
        return alarmReadUrl;
    }

    public void setAlarmReadUrl(String alarmReadUrl) {
        this.alarmReadUrl = alarmReadUrl;
    }

    public String getStaffListUrl() {
        return staffListUrl;
    }

    public void setStaffListUrl(String staffListUrl) {
        this.staffListUrl = staffListUrl;
    }
}
