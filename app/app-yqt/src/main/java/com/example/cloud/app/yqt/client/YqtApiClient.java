package com.example.cloud.app.yqt.client;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.example.cloud.platform.common.cache.TwoLevelCacheManager;
import com.example.cloud.app.yqt.config.YqtProperties;
import com.example.cloud.app.yqt.staff.EmployeeDirectory;
import com.example.cloud.app.yqt.support.HttpsTrust;
import com.example.cloud.app.yqt.support.YqtTrace;

/**
 * 一轻通（一轻控股综合协同办公平台）接口公共客户端。
 *
 * <p>待办、通知、预警三条通道共用本类：配置读取、access_token 拼装、HTTP、
 * 账号到友互通 userId 的映射、竹云免登地址包装、返回报文判定。</p>
 *
 * <p>配置来自 application.yml 的 {@code yqt.*}（原项目是 EOS 数据字典
 * {@code YQT_INTERFACE_INFO}），代码中不出现任何地址、密钥、appId。
 * 配置里缺哪项就走哪项的默认行为（不报错、不影响审批）。</p>
 *
 * <p>设计约束：本类被审批主流程（BPS 回调线程）调用，对外方法不抛受检异常；
 * 调用方只需关心返回值是否为空。</p>
 */
@Component
public class YqtApiClient {

    private static final Logger logger = LoggerFactory.getLogger(YqtApiClient.class);

    /** 原字典名，仅用于日志与自检文案 */
    public static final String DICT = "YQT_INTERFACE_INFO";

    // ---------------- 配置键（与 application.yml / 原字典一一对应） ----------------
    /** 开关：待办通道 */
    public static final String K_IS_OPEN = "IS_OPEN";
    /** 开关：OA 推送总闸；on/1/true 时不再推 OA（只推一轻通） */
    public static final String K_OA_PUSH_OFF = "OA_PUSH_OFF";
    /** 开关：我发起的 */
    public static final String K_INITIATE_OPEN = "INITIATE_OPEN";
    /** 开关：通知消息 */
    public static final String K_NOTIFY_OPEN = "NOTIFY_OPEN";
    /** 开关：预警消息 */
    public static final String K_ALARM_OPEN = "ALARM_OPEN";
    /** 开关：预警已读是否回写 BPS 待阅 */
    public static final String K_ALARM_READ_CONFIRM = "ALARM_READ_CONFIRM";
    /** 过滤器：不推送的通知类型码 */
    public static final String K_NOTIFY_TYPE_EXCLUDE = "NOTIFY_TYPE_EXCLUDE";

    /** 必填：网关地址 */
    public static final String K_BASE_URL = "BASE_URL";
    /** 必填：调用方 token */
    public static final String K_ACCESS_TOKEN = "ACCESS_TOKEN";
    /** 必填：应用标识；推送与标已读必须用同一个值 */
    public static final String K_APP_ID = "APP_ID";

    /** 换取 token 用：开放平台 appKey / appSecret（配了这两个就不再依赖静态 ACCESS_TOKEN） */
    public static final String K_APP_KEY = "APP_KEY";
    public static final String K_APP_SECRET = "APP_SECRET";
    /** 取 token 的完整地址；留空则由 BASE_URL 推导 */
    public static final String K_TOKEN_URL = "TOKEN_URL";

    /**
     * 待办跳转地址模板。支持占位符：{workitemId} {processInstId} {taskId} {docNumber}。
     *
     * <p>留空则直接用 OA 报文里的 pcUrl/mobileUrl（那份地址来自字典 OAInterface.MyURL，
     * 可能指向另一套环境）。配了模板就可以把跳转固定到当前环境的待办页。</p>
     */
    public static final String K_TODO_URL_TEMPLATE = "TODO_URL_TEMPLATE";

    /** 本地账号 → 员工邮箱的后缀（code 查不到时用 email 兜底），如 bjyq.com.cn */
    public static final String K_STAFF_EMAIL_SUFFIX = "STAFF_EMAIL_SUFFIX";
    /** 账号映射缓存有效期（分钟），0 = 每次都实时查 */
    public static final String K_USER_CACHE_TTL_MIN = "USER_CACHE_TTL_MIN";

    /**
     * 联调痕迹文件路径。非空时，关键步骤会追加写入该文件。
     *
     * <p>为什么需要：EOS 的 com.eos.system.log 只往控制台输出，不落 system.log，
     * 排查时看不到任何痕迹。这个开关让日志可控地落到一个普通文件里。
     * 生产留空即关闭。</p>
     */
    public static final String K_TRACE_FILE = "TRACE_FILE";

    /** 选填：我发起的来源标识 */
    public static final String K_SOURCE = "SOURCE";
    public static final String K_SERVICE_CODE = "SERVICE_CODE";
    public static final String K_CATCODE_1ST = "CATCODE_1ST";
    public static final String K_LABEL_CODE = "LABEL_CODE";
    public static final String K_TAB_ID = "TAB_ID";
    public static final String K_WRAP_TEMPLATE = "WRAP_TEMPLATE";
    public static final String K_NOTIFY_URL_TEMPLATE = "NOTIFY_URL_TEMPLATE";
    public static final String K_CALLBACK_TOKEN = "CALLBACK_TOKEN";
    public static final String K_CONNECT_TIMEOUT = "CONNECT_TIMEOUT";
    public static final String K_READ_TIMEOUT = "READ_TIMEOUT";

    /** 单接口地址覆盖键 */
    public static final String K_TODO_PUSH_URL = "TODO_PUSH_URL";
    public static final String K_TODO_DONE_URL = "TODO_DONE_URL";
    public static final String K_TODO_REVOKE_URL = "TODO_REVOKE_URL";
    public static final String K_INITIATE_URL = "INITIATE_URL";
    public static final String K_NOTIFY_PUSH_URL = "NOTIFY_PUSH_URL";
    public static final String K_NOTIFY_READ_URL = "NOTIFY_READ_URL";
    public static final String K_ALARM_PUSH_URL = "ALARM_PUSH_URL";
    public static final String K_ALARM_READ_URL = "ALARM_READ_URL";
    public static final String K_STAFF_LIST_URL = "STAFF_LIST_URL";

    /**
     * 必填项：BASE_URL / APP_ID，以及“取 token 的能力”三者缺一不可。
     *
     * <p>token 有两种来源，满足任一即可：</p>
     * <ul>
     *   <li>配置直接给 ACCESS_TOKEN（一轻通给长期 token 的情况）</li>
     *   <li>配置 APP_KEY + APP_SECRET（用 YqtTokenService 自动换取，2 小时有效）</li>
     * </ul>
     *
     * <p>2026-10-28 实测：不传 token 回 310001，传错回 310036，所以 token 必顶。
     * 方案文档把它标为“选填”，与网关实际行为不符，以实测为准。</p>
     */
    private static final String[] REQUIRED_KEYS = { K_BASE_URL, K_APP_ID };

    // ---------------- 接口默认路径（均可由配置 *_URL 覆盖） ----------------
    /** 待办新增 */
    public static final String PATH_TODO_PUSH = "/yonbip/uspace/rest/openapi/idempotent/todo/push";
    /** 待办转已办 */
    public static final String PATH_TODO_DONE = "/yonbip/uspace/rest/openapi/idempotent/todo/push/done";
    /** 待办撤回（删除） */
    public static final String PATH_TODO_REVOKE = "/yonbip/uspace/rest/openapi/idempotent/todo/push/revocation";
    /** 我发起的 */
    public static final String PATH_INITIATE = "/yonbip/uspace/messagecenter/server/initiate/push/openapi";
    /** 通知消息推送 */
    public static final String PATH_NOTIFY_PUSH = "/yonbip/uspace/rest/openapi/idempotent/work/notify/push";
    /** 通知消息标已读 */
    public static final String PATH_NOTIFY_READ = "/yonbip/uspace/rest/openapi/patch/work_notify/read";
    /** 预警消息推送 */
    public static final String PATH_ALARM_PUSH = "/yonbip/uspace/rest/openapi/idempotent/alarm/notify/push";
    /** 预警消息标已读 */
    public static final String PATH_ALARM_READ = "/yonbip/uspace/rest/openapi/patch/alarm_notify/read";
    /** 员工列表查询 */
    public static final String PATH_STAFF = "/yonbip/digitalModel/staff/list";

    private final YqtProperties cfg;
    private final YqtTokenService tokenService;
    private final EmployeeDirectory employees;
    private final YqtTrace tracer;

    /**
     * 账号映射的缓存名。
     *
     * <p>TTL 由 {@code integrated.cache.ttls.yqt-account} 决定（默认 43200 秒 = 12 小时，
     * 与原来的 USER_CACHE_TTL_MIN=720 一致）。</p>
     */
    public static final String CACHE_ACCOUNT = "yqt-account";

    /** 开关关闭只提示一次，避免每个工作项事件都刷日志 */
    private final Set<String> switchOffLogged =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    /**
     * 两级缓存：Caffeine（L1，进程内）+ Redis（L2，跨实例）。
     *
     * <p>原实现是两个 ConcurrentHashMap，服务拆成多实例后各存各的，
     * 同一账号在 4 个实例上要查 4 次一轻通、失效也无法同步。
     * 改为两级缓存后：L1 挡住高频读，L2 让所有实例共享同一份映射，
     * evict 时通过 Redis 频道广播让其它实例清掉自己的 L1。</p>
     *
     * <p>用字段注入且允许为空：{@code integrated.cache.enabled=false} 时
     * 容器里没有该 Bean，此时退化为"每次都实时查"。</p>
     */
    @Autowired(required = false)
    private TwoLevelCacheManager cacheManager;

    /**
     * 回环抑制标记。
     *
     * <p>回调线程里回写 BPS 待阅状态会再次触发 afterConfirm，若不加抑制就会反向
     * 再调一次一轻通标已读接口，形成"回调 -> 回写 -> 回调"的无谓往返。
     * 用 ThreadLocal 而不是全局开关，避免误伤其它线程的正常推送。</p>
     */
    private final ThreadLocal<Boolean> suppressed = new ThreadLocal<Boolean>();

    public YqtApiClient(YqtProperties cfg, YqtTokenService tokenService,
                        EmployeeDirectory employees, YqtTrace tracer) {
        this.cfg = cfg;
        this.tokenService = tokenService;
        this.employees = employees;
        this.tracer = tracer;
    }

    // ==================================================================
    // 配置读取（原 EOS 字典，现 application.yml）
    // ==================================================================

    /**
     * 读配置；任何异常都返回 null，配置不可用不应影响业务。
     *
     * <p><b>关键兼容：</b>EOS 的 getDictName 在“字典项不存在”时会把 key 自身当作值返回
     * （实测：读 MAP_hequn 得到字符串 "MAP_hequn"）。若不拦住，缺配的键会被当成
     * “有值”：MAP_ 映射直接拿 key 当 userId、WRAP_TEMPLATE 拿 key 当模板、
     * checkReady 也永远判不出缺失。这个兼容在 {@link YqtProperties#dict(String)} 里保留。</p>
     */
    public String dict(String key) {
        try {
            return cfg.dict(key);
        } catch (Throwable t) {
            return null;
        }
    }

    public int intDict(String key, int defVal) {
        String v = dict(key);
        if (isBlank(v)) {
            return defVal;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (Throwable t) {
            return defVal;
        }
    }

    /**
     * 判断某个开关是否打开，取值 on / 1 / true 视为打开。
     *
     * <p>两点容错：① 先 trim 再比较，配置里多了空格也能识别；
     * ② 关闭时打一条 info（每个开关只打一次），避免“开关没开”被当成“代码没跑”。</p>
     *
     * @param switchKey 配置键，例如 IS_OPEN、INITIATE_OPEN
     */
    public boolean isOpen(String switchKey) {
        String raw = dict(switchKey);
        String v = raw == null ? null : raw.trim();
        boolean open = "on".equalsIgnoreCase(v) || "1".equals(v) || "true".equalsIgnoreCase(v);
        if (!open && switchOffLogged.add(switchKey)) {
            logger.info("[YQT] 开关 " + switchKey + " 当前关闭（配置值="
                    + (raw == null ? "未配置" : "[" + raw + "]") + "），相关推送跳过");
        }
        return open;
    }

    /**
     * 必填项体检：BASE_URL / APP_ID / token 能力缺一不可。
     *
     * <p>与 IAM 那套的差别：IAM 缺配置时请求照发，靠对端报错倒推；
     * 一轻通接在审批链路上，缺配置时直接跳过，一条日志说清缺哪项，不浪费一次往返。</p>
     *
     * @param scene 场景名，只用于日志，例如“待办同步”“通知消息推送”
     * @return true 表示配置齐全，可以发请求
     */
    public boolean checkReady(String scene) {
        String missing = missingRequired();
        if (missing == null) {
            return true;
        }
        logger.warn("[YQT] " + scene + " 配置未就绪，缺少配置 " + DICT + "." + missing + "，本次跳过");
        tracer.trace(scene + " 配置未就绪，缺少 " + missing + "，本次跳过");
        return false;
    }

    /** 返回缺失的必填项（逗号分隔）；全部就绪返回 null */
    public String missingRequired() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < REQUIRED_KEYS.length; i++) {
            if (isBlank(dict(REQUIRED_KEYS[i]))) {
                if (sb.length() > 0) {
                    sb.append("，");
                }
                sb.append(REQUIRED_KEYS[i]);
            }
        }
        // token 两选一：静态 ACCESS_TOKEN，或 APP_KEY + APP_SECRET
        boolean hasStatic = !isBlank(dict(K_ACCESS_TOKEN));
        boolean hasPair = !isBlank(dict(K_APP_KEY)) && !isBlank(dict(K_APP_SECRET));
        if (!hasStatic && !hasPair) {
            if (sb.length() > 0) {
                sb.append("，");
            }
            sb.append("ACCESS_TOKEN（或 APP_KEY+APP_SECRET）");
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    // ==================================================================
    // 对外动作（三条通道共用）
    // ==================================================================

    /**
     * 调用一轻通接口。
     *
     * @param urlDictKey  配置该接口完整地址的键（如 TODO_PUSH_URL），留空则用 BASE_URL + 默认路径
     * @param defaultPath 默认路径常量
     * @param json        请求体 JSON
     * @return 返回报文；网络异常返回空串
     */
    public String post(String urlDictKey, String defaultPath, String json) {
        try {
            return doPost(resolveUrl(urlDictKey, defaultPath), json);
        } catch (Throwable t) {
            logger.warn("[YQT] 调用失败：" + defaultPath + "，原因=" + t.getMessage());
            return "";
        }
    }

    /** 统一判定返回值并留痕 */
    public void judge(String actionName, String srcMsgId, String resp, String docNumber) {
        if (isBlank(resp)) {
            logger.warn("[YQT] " + actionName + " 无返回。srcMsgId=" + srcMsgId + ", 单号=" + docNumber);
            return;
        }
        boolean ok = false;
        String detail = "";
        try {
            JSONObject jo = JSON.parseObject(resp);
            ok = jo != null && "200".equals(jo.getString("code"));
            if (ok) {
                // 外层 code=200 只代表网关受理；消息中心真正结果在 data.flag（0=成功）
                JSONObject data = jo.getJSONObject("data");
                if (data != null) {
                    long flag = data.getLongValue("flag");
                    detail = "flag=" + flag + ", msg=" + data.getString("msg");
                    if (flag != 0L) {
                        ok = false;
                    }
                }
            }
        } catch (Throwable t) {
            logger.warn("[YQT] " + actionName + " 返回报文无法解析：" + brief(resp));
            return;
        }
        if (ok) {
            logger.info("[YQT] " + actionName + " 成功。srcMsgId=" + srcMsgId + ", 单号=" + docNumber);
            tracer.trace(actionName + " 成功 | " + detail + " | srcMsgId=" + srcMsgId + " | 单号=" + docNumber);
        } else {
            tracer.trace(actionName + " 失败 | " + detail + " | srcMsgId=" + srcMsgId + " | 单号=" + docNumber
                    + " | 返回=" + brief(resp));
            logger.warn("[YQT] " + actionName + " 失败。srcMsgId=" + srcMsgId + ", 单号=" + docNumber
                    + ", 返回=" + brief(resp));
        }
    }

    // ==================================================================
    // 账号映射：本地登录账号 -> 友互通 userId
    // ==================================================================

    /**
     * 一轻通的接收人字段必须是友互通 userId（GUID），不是本地登录账号。
     *
     * <p>取值顺序：配置直接映射 MAP_账号 -> 两级缓存（Caffeine + Redis）-> staff/list 按 code 查询。
     * 查不到返回 null，由调用方跳过推送——宁可少推一条，也不能推给错误的人。</p>
     */
    public String mapYyUserId(final String localAccount) {
        if (isBlank(localAccount)) {
            return null;
        }
        final String account = localAccount.trim();

        // 1. 配置直接映射：人工覆盖（应急 / 特例），大部分人不需要配
        String direct = dict("MAP_" + account);
        if (!isBlank(direct) && !direct.trim().toUpperCase().startsWith("MAP_")) {
            return direct.trim();
        }

        // 2. 两级缓存：L1 Caffeine 命中直接返回；未命中查 Redis；
        //    都未命中才走下面的 loader（实时查一轻通）。
        //    USER_CACHE_TTL_MIN=0 表示不缓存，此时绕过缓存直接查。
        long ttlMin = intDict(K_USER_CACHE_TTL_MIN, 720);
        if (ttlMin <= 0 || cacheManager == null) {
            return lookupYyUserId(account);
        }
        String userId = cacheManager.get(CACHE_ACCOUNT, account, String.class,
                new java.util.function.Supplier<String>() {
                    @Override
                    public String get() {
                        return lookupYyUserId(account);
                    }
                });
        return isBlank(userId) ? null : userId;
    }

    /**
     * 实时查询一轻通员工列表（不走缓存）。
     *
     * <p><b>失败绝不缓存</b>：调用方（{@link #mapYyUserId}）只在拿到非空结果时写缓存，
     * 因为一次网络抖动就会把"查不到"锁定一整个 TTL
     * （现场事故：DNS 不通时首次失败被缓存 12 小时，DNS 恢复后仍然静默不推）。</p>
     */
    private String lookupYyUserId(String account) {
        // 调 staff/list，按可靠度依次尝试：
        //    ① 本地 EMPCODE（将来若与一轻通工号一致则最准）
        //    ② 本地 EMPNAME（当前唯一能对上的字段，同名多条不推）
        //    ③ email（可选，配了后缀才启用）
        String userId = null;
        String empCode = localEmpField(account, "empcode");
        if (!isBlank(empCode)) {
            userId = queryStaff("code", empCode, false);
        }
        if (isBlank(userId)) {
            String empName = localEmpField(account, "empname");
            if (!isBlank(empName)) {
                userId = queryStaff("name", empName, true);
            }
        }
        if (isBlank(userId)) {
            String suffix = dict(K_STAFF_EMAIL_SUFFIX);
            if (!isBlank(suffix)) {
                String email = account.indexOf('@') >= 0 ? account : account + "@" + suffix.trim();
                userId = queryStaff("email", email, false);
            }
        }

        if (isBlank(userId)) {
            logger.warn("[YQT] 一轻通员工列表中查不到该账号（不缓存，下次重试）：" + account);
            tracer.trace("账号映射失败（不缓存，下次重试）：" + account);
            return null;
        }
        logger.info("[YQT] 账号映射成功：" + account + " -> " + userId);
        tracer.trace("账号映射 " + account + " -> " + userId);
        return userId;
    }

    /**
     * 本地账号 → ORG_EMPLOYEE 的指定字段（如 empcode / empname）。
     *
     * <p>本地 ORG_EMPLOYEE.USERID 是登录名（hequn），EMPCODE 当前也等于登录名，
     * 而一轻通 staff/list 的 code 是工号（106696），两边对不上；
     * 当前能对上的只有姓名（EMPNAME）。</p>
     */
    private String localEmpField(String account, String field) {
        try {
            String v = employees.findField(account, field);
            if (isBlank(v)) {
                tracer.trace("本地员工 userid=" + account + " 无 " + field);
                return null;
            }
            return v.trim();
        } catch (Throwable t) {
            logger.warn("[YQT] 查询本地员工字段失败，账号=" + account + "，字段=" + field
                    + "，原因=" + t.getMessage());
            return null;
        }
    }

    /**
     * 按指定字段调员工列表查询（field 可取 code / email / name / mobile）。
     *
     * @return 首个命中的 user_id；查不到或出错返回 null
     */
    private String queryStaff(String field, String value, boolean requireUnique) {
        try {
            JSONObject req = new JSONObject();
            req.put("pageIndex", 1);
            req.put("pageSize", 10);
            req.put(field, value);
            String resp = doPost(resolveUrl(K_STAFF_LIST_URL, PATH_STAFF), req.toJSONString());
            if (isBlank(resp)) {
                return null;
            }
            JSONObject jo = JSON.parseObject(resp);
            if (jo == null || !"200".equals(jo.getString("code"))) {
                logger.warn("[YQT] 员工查询失败 " + field + "=" + value + "，返回=" + brief(resp));
                return null;
            }
            JSONObject data = jo.getJSONObject("data");
            JSONArray records = data == null ? null : data.getJSONArray("recordList");
            if (records == null || records.isEmpty()) {
                tracer.trace("员工查询 " + field + "=" + value + " 无结果");
                return null;
            }
            if (requireUnique && records.size() > 1) {
                // 同名多条：宁可不推，也不推错人；需要时用 MAP_账号 显式指定
                logger.warn("[YQT] 员工查询 " + field + "=" + value + " 命中 " + records.size()
                        + " 条，无法确定唯一接收人，已跳过（可用配置 MAP_账号 指定）");
                tracer.trace("员工查询 " + field + "=" + value + " 命中 " + records.size() + " 条，已跳过");
                return null;
            }
            JSONObject first = records.getJSONObject(0);
            String userId = first == null ? null : first.getString("user_id");
            if (isBlank(userId)) {
                logger.warn("[YQT] 员工查询结果缺少 user_id，" + field + "=" + value);
                return null;
            }
            tracer.trace("员工查询 " + field + "=" + value + " -> " + userId);
            return userId;
        } catch (Throwable t) {
            logger.warn("[YQT] 员工查询异常 " + field + "=" + value + "，原因=" + t.getMessage());
            return null;
        }
    }

    /** 供排障：清空账号映射缓存（本地 + Redis 并广播其它实例） */
    public void clearUserCache() {
        if (cacheManager != null) {
            cacheManager.evictAll(CACHE_ACCOUNT);
        }
        logger.info("[YQT] 账号映射缓存已清空");
    }

    // ==================================================================
    // 跳转地址包装（竹云免登）
    // ==================================================================

    /**
     * 一轻通要求跳转地址套竹云包装：
     * ${domain.url}/c-kk-kkfw-yiqing/ssourl/custom?uSpaceOpenType=_blank&code=${esncode}&redirect=urlencode(目标地址)
     *
     * <p>模板放配置 WRAP_TEMPLATE，用 {urlencode} 占位；留空则原样返回
     * （联调阶段先直连我方地址，等一轻通给出 esncode 获取方式再开包装）。</p>
     */
    public String wrapUrl(String target) {
        if (isBlank(target)) {
            return null;
        }
        String template = dict(K_WRAP_TEMPLATE);
        if (isBlank(template)) {
            return target;
        }
        try {
            String encoded = URLEncoder.encode(target, "UTF-8");
            if (template.indexOf("{urlencode}") >= 0) {
                return template.replace("{urlencode}", encoded);
            }
            if (template.indexOf("{redirect}") >= 0) {
                return template.replace("{redirect}", encoded);
            }
            return template + encoded;
        } catch (Throwable t) {
            logger.warn("[YQT] 跳转地址包装失败，按原地址推送：" + t.getMessage());
            return target;
        }
    }

    // ==================================================================
    // 回环抑制（供回调线程使用）
    // ==================================================================

    public void beginSuppress() {
        suppressed.set(Boolean.TRUE);
    }

    public void endSuppress() {
        suppressed.remove();
    }

    /** 当前线程是否处于"回写 BPS 状态"过程中，此期间不应再反向调用一轻通 */
    public boolean isSuppressed() {
        return Boolean.TRUE.equals(suppressed.get());
    }

    // ==================================================================
    // HTTP
    // ==================================================================

    /** 地址解析：配置优先给单接口全地址，否则 BASE_URL + 默认路径 */
    public String resolveUrl(String urlDictKey, String defaultPath) {
        if (!isBlank(urlDictKey)) {
            String v = dict(urlDictKey);
            if (!isBlank(v)) {
                return v.trim();
            }
        }
        String base = dict(K_BASE_URL);
        if (isBlank(base)) {
            throw new IllegalStateException("配置 " + DICT + ".BASE_URL 未配置");
        }
        String b = base.trim();
        if (b.endsWith("/")) {
            b = b.substring(0, b.length() - 1);
        }
        return b + defaultPath;
    }

    private String doPost(String urlStr, String json) throws Exception {
        // token 优先用动态换取（APP_KEY/APP_SECRET），否则回退配置里的静态 ACCESS_TOKEN
        String token = tokenService.getToken();
        if (isBlank(token)) {
            token = dict(K_ACCESS_TOKEN);
        }
        StringBuilder full = new StringBuilder(urlStr);
        if (!isBlank(token)) {
            full.append(urlStr.indexOf('?') >= 0 ? "&" : "?");
            full.append("access_token=").append(URLEncoder.encode(token.trim(), "UTF-8"));
        }
        HttpURLConnection conn = null;
        try {
            HttpsTrust.allowAll();
            URL url = new URL(full.toString());
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(intDict(K_CONNECT_TIMEOUT, 10000));
            conn.setReadTimeout(intDict(K_READ_TIMEOUT, 15000));
            conn.setDoOutput(true);
            conn.setDoInput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
            conn.setRequestProperty("Accept", "application/json");

            byte[] bytes = json.getBytes("UTF-8");
            conn.setRequestProperty("Content-Length", String.valueOf(bytes.length));
            OutputStream os = conn.getOutputStream();
            try {
                os.write(bytes);
                os.flush();
            } finally {
                os.close();
            }

            int code = conn.getResponseCode();
            String body = readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (code >= 400) {
                logger.warn("[YQT] HTTP " + code + "，地址=" + maskToken(full.toString()) + "，返回=" + brief(body));
            }
            return body;
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignore) {
                    // ignore
                }
            }
        }
    }

    private String readAll(InputStream in) throws Exception {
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

    // ==================================================================
    // 小工具
    // ==================================================================

    /**
     * 联调痕迹：把关键事件追加写入痕迹文件（UTF-8）。
     *
     * <p>EOS 的 logger 只往控制台输出，排查时读不到；这个口子用于把待办推送的
     * 关键步骤落成一个普通文本文件。任何异常都吞掉，不影响主流程。</p>
     */
    public void trace(String msg) {
        tracer.trace(msg);
    }

    /** 痕迹文件路径，供演示页展示 */
    public String tracePath() {
        return tracer.currentPath();
    }

    public static boolean isBlank(String s) {
        return s == null || s.trim().length() == 0 || "null".equals(s.trim());
    }

    public static String firstNotBlank(JSONObject jo, String... keys) {
        if (jo == null) {
            return null;
        }
        for (int i = 0; i < keys.length; i++) {
            String v = jo.getString(keys[i]);
            if (!isBlank(v)) {
                return v.trim();
            }
        }
        return null;
    }

    public static void putIfNotBlank(JSONObject body, String key, String value) {
        if (!isBlank(value)) {
            body.put(key, value.trim());
        }
    }

    public static String brief(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 500 ? s.substring(0, 500) + "..." : s;
    }

    /** 日志里不能出现完整 access_token */
    private static String maskToken(String url) {
        int idx = url.indexOf("access_token=");
        if (idx < 0) {
            return url;
        }
        int end = url.indexOf('&', idx);
        String head = url.substring(0, idx) + "access_token=";
        String tail = url.substring(idx + "access_token=".length(), end < 0 ? url.length() : end);
        String masked = tail.length() <= 8 ? "****" : tail.substring(0, 4) + "****" + tail.substring(tail.length() - 4);
        return head + masked + (end < 0 ? "" : url.substring(end));
    }

    /** 供排障：查看当前配置是否就绪 */
    public Map<String, String> selfCheck() {
        Map<String, String> m = new HashMap<String, String>();
        String missing = missingRequired();
        m.put("READY", missing == null ? "true" : "false");
        m.put("MISSING_REQUIRED", missing == null ? "" : missing);
        m.put("IS_OPEN", String.valueOf(isOpen(K_IS_OPEN)));
        m.put("INITIATE_OPEN", String.valueOf(isOpen(K_INITIATE_OPEN)));
        m.put("NOTIFY_OPEN", String.valueOf(isOpen(K_NOTIFY_OPEN)));
        m.put("ALARM_OPEN", String.valueOf(isOpen(K_ALARM_OPEN)));
        m.put("ALARM_READ_CONFIRM", String.valueOf(isOpen(K_ALARM_READ_CONFIRM)));
        m.put("BASE_URL", dict(K_BASE_URL));
        m.put("APP_ID", dict(K_APP_ID));
        m.put("SOURCE", dict(K_SOURCE));
        m.put("ACCESS_TOKEN_SET", isBlank(dict(K_ACCESS_TOKEN)) ? "false" : "true");
        m.put("APP_KEY_SET", isBlank(dict(K_APP_KEY)) ? "false" : "true");
        m.put("APP_SECRET_SET", isBlank(dict(K_APP_SECRET)) ? "false" : "true");
        m.put("TOKEN_MODE", (isBlank(dict(K_ACCESS_TOKEN))
                ? (isBlank(dict(K_APP_KEY)) ? "none" : "dynamic")
                : "static"));
        m.put("WRAP_TEMPLATE_SET", isBlank(dict(K_WRAP_TEMPLATE)) ? "false" : "true");
        m.put("CALLBACK_TOKEN_SET", isBlank(dict(K_CALLBACK_TOKEN)) ? "false" : "true");
        m.put("TRACE_FILE", tracePath());
        return m;
    }
}
