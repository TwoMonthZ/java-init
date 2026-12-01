package com.example.cloud.app.yqt.service;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.example.cloud.app.yqt.bps.BpsGateway;
import com.example.cloud.app.yqt.client.YqtApiClient;

/**
 * 一轻控股综合协同办公平台（一轻通）待办同步客户端。
 *
 * <p>实现依据：《一轻控股综合协同办公平台待办集成方案 V20260730》（用友网络）。
 * 我方单向调用一轻通 iuap-api-gateway，待办链路一轻通不回调我方。</p>
 *
 * <p>覆盖接口（路径见 {@link YqtApiClient}）：</p>
 * <pre>
 * 待办新增  PATH_TODO_PUSH
 * 转已办    PATH_TODO_DONE
 * 待办撤回  PATH_TODO_REVOKE
 * 我发起的  PATH_INITIATE
 * </pre>
 *
 * <p><b>srcMsgId 口径（重要）：</b>一轻通把 srcMsgId 当幂等键，"同一消息id只接收一次，
 * 第二次不处理且直接返回成功"。因此新增、转已办、撤回必须用<b>不同</b>的 srcMsgId，
 * 否则转已办会被当成重复消息静默丢弃，表现是"待办永远办不掉、接口还返回成功"。</p>
 *
 * <p>设计约束：本类被审批主流程调用，任何异常都不允许向外抛出，
 * 否则会导致审批提交失败。全部异常在内部捕获并记录日志。</p>
 */
@Service
public class YqtTodoSyncService {

    private static final Logger logger = LoggerFactory.getLogger(YqtTodoSyncService.class);

    // ---------------- busitype 口径（与 WorkListChangeNotifier.doWF2OARest 调用一致） ----------------
    /** 生成工作项 -> 待办新增 */
    public static final String BUSI_INSERT = "insertWF";
    /** 工作项办理完成 -> 转已办（两处调用点写法不同，都兼容） */
    public static final String BUSI_UPDATE_A = "updataWF";
    public static final String BUSI_UPDATE_B = "updateWF";
    /** 单个工作项删除 -> 待办撤回 */
    public static final String BUSI_DELETE = "deleteWF";
    /** 整个流程删除 -> 待办撤回（批量） */
    public static final String BUSI_DELETE_PR = "deletePR";

    // ---------------- 动作 ----------------
    private static final String ACT_PUSH = "push";
    private static final String ACT_DONE = "done";
    private static final String ACT_REVOKE = "revoke";

    /** srcMsgId 业务标识前缀（一轻通要求格式"业务标识:唯一编码"） */
    private static final String SRC_BIZ = "YQT";

    // ---------------- 我发起的：状态口径 ----------------
    private static final String ST_IN_PROGRESS = "IN_PROGRES";
    private static final String ST_END = "END";
    private static final String ST_REJECT = "REJECT";

    // ---------------- BPS 流程实例状态 ----------------
    /** 未启动（1）、运行（2）、挂起（3）、完成（7）、终止（8） */
    private static final int PROC_COMPLETED = 7;
    private static final int PROC_TERMINATED = 8;

    private final YqtApiClient api;
    private final BpsGateway bps;

    public YqtTodoSyncService(YqtApiClient api, BpsGateway bps) {
        this.api = api;
        this.bps = bps;
    }

    // ==================================================================
    // 对外唯一入口
    // ==================================================================

    /**
     * 按 busitype 把工作项变更同步到一轻通。
     *
     * @param busitype  业务类型，取自现有 OA 推送的同名参数
     * @param jsonStr   现有 OA 推送打包好的 JSON（OaProcessApiDTO 数组或其单对象）
     * @param docNumber 业务单号（流程实例号）
     * @param busicode  工作项 ID（deletePR 时可能是多个 ID 拼接串）
     */
    public void sync(String busitype, String jsonStr, String docNumber, String busicode) {
        try {
            String action = actionOf(busitype);
            if (action == null) {
                api.trace("busitype 未识别，跳过：" + busitype);
                return;
            }
            api.trace("sync 进入 busitype=" + busitype + " action=" + action
                    + " docNumber=" + docNumber + " busicode=" + busicode);
            // 两个开关必须平行判断：否则 IS_OPEN=off 时，“我发起的”永远跑不到
            boolean todoOpen = api.isOpen(YqtApiClient.K_IS_OPEN);
            boolean initOpen = api.isOpen(YqtApiClient.K_INITIATE_OPEN);
            if (!todoOpen && !initOpen) {
                logger.debug("[YQT] 待办与我发起的均未开启，跳过：" + busitype);
                api.trace("两个开关都关，跳过 busitype=" + busitype);
                return;
            }
            api.trace("开关 todoOpen=" + todoOpen + " initOpen=" + initOpen);
            if (!api.checkReady("待办同步")) {
                return;
            }
            List<JSONObject> items = unpack(jsonStr);
            if (items.isEmpty()) {
                logger.warn("[YQT] 报文为空，无法解析待办数据。busitype=" + busitype + ", docNumber=" + docNumber);
                api.trace("报文为空，跳过 busitype=" + busitype);
                return;
            }
            if (todoOpen) {
                for (int i = 0; i < items.size(); i++) {
                    JSONObject item = items.get(i);
                    try {
                        if (ACT_PUSH.equals(action)) {
                            doPush(item, docNumber);
                        } else if (ACT_DONE.equals(action)) {
                            doDone(item, docNumber);
                        } else if (ACT_REVOKE.equals(action)) {
                            doRevoke(item, busicode);
                        }
                    } catch (Throwable t) {
                        logger.error("[YQT] 单条待办同步失败，已跳过。busitype=" + busitype
                                + ", docNumber=" + docNumber + ", 原因=" + t.getMessage(), t);
                    }
                }
            }
            // 我发起的：与待办同一份报文，按流程当前状态整体刷新一次
            if (initOpen) {
                try {
                    doInitiate(items, action, docNumber);
                } catch (Throwable t) {
                    logger.error("[YQT] 我发起的同步失败，已跳过。docNumber=" + docNumber
                            + ", 原因=" + t.getMessage(), t);
                }
            }
        } catch (Throwable t) {
            // 绝不能影响审批主流程
            logger.error("[YQT] 一轻通待办同步异常（不影响审批）：busitype=" + busitype
                    + ", docNumber=" + docNumber + ", 原因=" + t.getMessage(), t);
        }
    }

    /** busitype -> 动作；未识别的返回 null（不推送） */
    private String actionOf(String busitype) {
        if (busitype == null) {
            return null;
        }
        if (BUSI_INSERT.equals(busitype)) {
            return ACT_PUSH;
        }
        if (BUSI_UPDATE_A.equals(busitype) || BUSI_UPDATE_B.equals(busitype)) {
            return ACT_DONE;
        }
        if (BUSI_DELETE.equals(busitype) || BUSI_DELETE_PR.equals(busitype)) {
            return ACT_REVOKE;
        }
        return null;
    }

    // ==================================================================
    // 三个待办动作
    // ==================================================================

    /** 待办新增 */
    private void doPush(JSONObject item, String docNumber) {
        String workId = YqtApiClient.firstNotBlank(item, "workId", "processId");
        String taskId = YqtApiClient.firstNotBlank(item, "taskId");
        if (YqtApiClient.isBlank(workId) || YqtApiClient.isBlank(taskId)) {
            logger.warn("[YQT] 待办新增缺少 workId/taskId，跳过。docNumber=" + docNumber);
            api.trace("待办新增跳过：缺 workId/taskId，docNumber=" + docNumber);
            return;
        }
        // 接收人：OA 报文中 operatorId 是办理人的本地登录账号
        String operatorAccount = YqtApiClient.firstNotBlank(item, "operatorId");
        String yyUserId = api.mapYyUserId(operatorAccount);
        if (YqtApiClient.isBlank(yyUserId)) {
            // 宁可跳过并留痕，也不能推给错误的人
            logger.warn("[YQT] 接收人无法映射到友互通 userId，跳过待办新增。本地账号=" + operatorAccount
                    + ", 工作项=" + taskId + ", 单号=" + docNumber);
            api.trace("待办新增跳过：接收人无法映射，本地账号=" + operatorAccount
                    + "，工作项=" + taskId + "，单号=" + docNumber);
            return;
        }

        JSONObject body = new JSONObject();
        body.put("srcMsgId", buildSrcMsgId(workId, taskId, "PUSH"));
        body.put("businessKey", buildBusinessKey(workId, taskId));
        JSONArray userIds = new JSONArray();
        userIds.add(yyUserId);
        body.put("yyUserIds", userIds);

        String title = YqtApiClient.firstNotBlank(item, "title");
        String taskName = YqtApiClient.firstNotBlank(item, "task");
        String processType = YqtApiClient.firstNotBlank(item, "processType");
        body.put("title", YqtApiClient.isBlank(title) ? ("待办：" + docNumber) : title);
        body.put("content", buildContent(taskName, processType, docNumber));

        String webUrl = buildJumpUrl(item, docNumber);
        String mUrl = buildJumpUrl(item, docNumber);
        YqtApiClient.putIfNotBlank(body, "webUrl", webUrl);
        YqtApiClient.putIfNotBlank(body, "mUrl", mUrl);

        putCommonKeys(body);

        // 发起人 / 上一审批人：一轻通要求是友互通 userId，不能填本地账号
        String commitUserId = api.mapYyUserId(YqtApiClient.firstNotBlank(item, "createUserId"));
        YqtApiClient.putIfNotBlank(body, "commitUserId", commitUserId);
        YqtApiClient.putIfNotBlank(body, "preAuditUserId", api.mapYyUserId(
                YqtApiClient.firstNotBlank(item, "preAuditUserId", "preOperatorId")));

        // 记下发出去的报文关键字段，用于核对 appId / 分类 / 收件人
        api.trace("待办报文 appId=" + body.getString("appId")
                + " catcode1st=" + body.getString("catcode1st")
                + " yyUserIds=" + body.getJSONArray("yyUserIds")
                + " businessKey=" + body.getString("businessKey")
                + " webUrl=" + body.getString("webUrl")
                + " title=" + body.getString("title"));
        String resp = api.post(YqtApiClient.K_TODO_PUSH_URL, YqtApiClient.PATH_TODO_PUSH, body.toJSONString());
        api.judge("待办新增", body.getString("srcMsgId"), resp, docNumber);
    }

    /** 转已办 */
    private void doDone(JSONObject item, String docNumber) {
        String workId = YqtApiClient.firstNotBlank(item, "workId", "processId");
        String taskId = YqtApiClient.firstNotBlank(item, "taskId");
        if (YqtApiClient.isBlank(workId) || YqtApiClient.isBlank(taskId)) {
            logger.warn("[YQT] 转已办缺少 workId/taskId，跳过。docNumber=" + docNumber);
            api.trace("转已办跳过：缺 workId/taskId，docNumber=" + docNumber);
            return;
        }
        JSONObject body = new JSONObject();
        body.put("srcMsgId", buildSrcMsgId(workId, taskId, "DONE"));
        body.put("businessKey", buildBusinessKey(workId, taskId));
        putCommonKeys(body);

        String operatorAccount = YqtApiClient.firstNotBlank(item, "operatorId");
        String yyUserId = api.mapYyUserId(operatorAccount);
        if (YqtApiClient.isBlank(yyUserId)) {
            logger.warn("[YQT] 转已办接收人无法映射，跳过。本地账号=" + operatorAccount + ", 工作项=" + taskId);
            api.trace("转已办跳过：账号无法映射，账号=" + operatorAccount + "，工作项=" + taskId);
            return;
        }
        body.put("yyUserId", yyUserId);

        String webUrl = buildJumpUrl(item, docNumber);
        String mUrl = buildJumpUrl(item, docNumber);
        YqtApiClient.putIfNotBlank(body, "webUrl", webUrl);
        YqtApiClient.putIfNotBlank(body, "mobileUrl", mUrl);

        String resp = api.post(YqtApiClient.K_TODO_DONE_URL, YqtApiClient.PATH_TODO_DONE, body.toJSONString());
        api.judge("转已办", body.getString("srcMsgId"), resp, docNumber);
    }

    /** 待办撤回 */
    private void doRevoke(JSONObject item, String busicode) {
        String workId = YqtApiClient.firstNotBlank(item, "workId", "processId");
        String taskId = YqtApiClient.firstNotBlank(item, "taskId");
        if (YqtApiClient.isBlank(workId) && YqtApiClient.isBlank(busicode)) {
            logger.warn("[YQT] 待办撤回缺少工作项标识，跳过。");
            return;
        }
        if (YqtApiClient.isBlank(taskId)) {
            // deletePR 场景报文里可能拿不到 taskId，退回用 busicode（调用方传入的工作项 ID）
            taskId = busicode;
        }
        JSONObject body = new JSONObject();
        body.put("srcMsgId", buildSrcMsgId(workId, taskId, "REVOKE"));
        body.put("businessKey", buildBusinessKey(workId, taskId));
        putCommonKeys(body);

        String operatorAccount = YqtApiClient.firstNotBlank(item, "operatorId");
        String yyUserId = api.mapYyUserId(operatorAccount);
        YqtApiClient.putIfNotBlank(body, "yyUserId", yyUserId);

        String resp = api.post(YqtApiClient.K_TODO_REVOKE_URL, YqtApiClient.PATH_TODO_REVOKE, body.toJSONString());
        api.judge("待办撤回", body.getString("srcMsgId"), resp, busicode);
    }

    // ==================================================================
    // 我发起的
    // ==================================================================

    /**
     * 把流程的发起记录同步到一轻通"我发起的"。
     *
     * <p>一轻通用 source + busId 定位唯一业务数据，busTs 更新旧数据；因此每次变更都推、
     * 用 busTs 覆盖，不需要我方维护状态表。srcMsgId 要求"每次都不一样"，故带时间戳。</p>
     *
     * <p>状态取值：IN_PROGRES 处理中 / END 已完成 / REJECT 已退回。流程删除时置 delete=true。</p>
     */
    private void doInitiate(List<JSONObject> items, String action, String docNumber) {
        JSONObject first = items.get(0);
        String workId = YqtApiClient.firstNotBlank(first, "workId", "processId");
        String busId = YqtApiClient.isBlank(docNumber) ? workId : docNumber.trim();
        if (YqtApiClient.isBlank(busId)) {
            logger.warn("[YQT] 我发起的缺少单号/流程实例标识，跳过。");
            return;
        }
        if (busId.length() > 200) {
            busId = busId.substring(0, 200);
        }

        String source = api.dict(YqtApiClient.K_SOURCE);
        if (YqtApiClient.isBlank(source)) {
            logger.warn("[YQT] 配置 " + YqtApiClient.DICT + ".SOURCE 未配置，跳过我发起的。单号=" + busId);
            return;
        }

        // 发起人：OA 报文中 createUserId 是流程发起人的本地登录账号
        String creatorAccount = YqtApiClient.firstNotBlank(first, "createUserId");
        String yyUserId = api.mapYyUserId(creatorAccount);
        if (YqtApiClient.isBlank(yyUserId)) {
            logger.warn("[YQT] 我发起的：发起人无法映射到友互通 userId，跳过。本地账号=" + creatorAccount
                    + ", 单号=" + busId);
            return;
        }

        JSONObject body = new JSONObject();
        body.put("busId", busId);
        body.put("source", source.trim());
        body.put("userId", yyUserId);
        body.put("srcMsgId", SRC_BIZ + ":INIT:" + busId + ":" + System.currentTimeMillis());
        String title = YqtApiClient.firstNotBlank(first, "title");
        body.put("title", YqtApiClient.isBlank(title) ? ("流程：" + busId) : title);
        body.put("busTs", System.currentTimeMillis());

        Long initiateTs = first.getLong("businessCreateTime");
        if (initiateTs != null && initiateTs.longValue() > 0L) {
            body.put("initiateTs", initiateTs);
        }
        Long endTs = first.getLong("businessEndTime");
        if (endTs != null && endTs.longValue() > 0L) {
            body.put("endTs", String.valueOf(endTs));
        }

        YqtApiClient.putIfNotBlank(body, "webUrl", api.wrapUrl(YqtApiClient.firstNotBlank(first, "pcUrl")));
        YqtApiClient.putIfNotBlank(body, "mobileUrl",
                api.wrapUrl(YqtApiClient.firstNotBlank(first, "mobileUrl")));
        YqtApiClient.putIfNotBlank(body, "catCode1st", api.dict(YqtApiClient.K_CATCODE_1ST));

        if (ACT_REVOKE.equals(action)) {
            // 流程/工作项被删除：让一轻通把这条"我发起的"从列表里去掉
            body.put("delete", Boolean.TRUE);
        } else {
            body.put("status", resolveInitiateStatus(workId));
        }

        String resp = api.post(YqtApiClient.K_INITIATE_URL, YqtApiClient.PATH_INITIATE, body.toJSONString());
        api.judge("我发起的", body.getString("srcMsgId"), resp, busId);
    }

    /** 用流程实例状态推一轻通状态；查询失败按"处理中"，宁可不结束也不误判为已完成 */
    private String resolveInitiateStatus(String processInstId) {
        if (YqtApiClient.isBlank(processInstId)) {
            return ST_IN_PROGRESS;
        }
        try {
            long pid = Long.parseLong(processInstId.trim());
            int state = bps.queryProcessState(String.valueOf(pid));
            if (state == PROC_COMPLETED) {
                return ST_END;
            }
            if (state == PROC_TERMINATED) {
                return ST_REJECT;
            }
            return ST_IN_PROGRESS;
        } catch (Throwable t) {
            logger.warn("[YQT] 查询流程状态失败，按处理中推送。流程实例=" + processInstId
                    + "，原因=" + t.getMessage());
            return ST_IN_PROGRESS;
        }
    }

    // ==================================================================
    // 报文解析与字段拼装
    // ==================================================================

    /**
     * 待办跳转地址：优先用配置 TODO_URL_TEMPLATE 拼（可固定到当前环境），
     * 未配置时退回 OA 报文里的 pcUrl（那份来自 OAInterface.MyURL，可能指向其它环境），
     * 最后统一套竹云免登包装。
     */
    private String buildJumpUrl(JSONObject item, String docNumber) {
        String tpl = api.dict(YqtApiClient.K_TODO_URL_TEMPLATE);
        if (!YqtApiClient.isBlank(tpl)) {
            String workitemId = YqtApiClient.firstNotBlank(item, "taskId");
            String processInstId = YqtApiClient.firstNotBlank(item, "processId", "workId");
            // 报文里没有 processDefID/activityDefID，从 OA 给的 pcUrl 里取
            String pcUrl = YqtApiClient.firstNotBlank(item, "pcUrl");
            String processDefId = paramOf(pcUrl, "processDefID");
            String activityDefId = paramOf(pcUrl, "activityDefID");
            String url = tpl.trim()
                    .replace("{workitemId}", nvl(workitemId))
                    .replace("{taskId}", nvl(workitemId))
                    .replace("{processInstId}", nvl(processInstId))
                    .replace("{processDefId}", nvl(processDefId))
                    .replace("{activityDefId}", nvl(activityDefId))
                    .replace("{docNumber}", nvl(docNumber));
            return api.wrapUrl(cleanUrl(url));
        }
        return api.wrapUrl(cleanUrl(YqtApiClient.firstNotBlank(item, "pcUrl")));
    }

    /** 从 URL 的 query 里取参数值（找不到返回 null） */
    private static String paramOf(String url, String name) {
        if (url == null) {
            return null;
        }
        int i = url.indexOf(name + "=");
        if (i < 0) {
            return null;
        }
        int start = i + name.length() + 1;
        int end = url.indexOf('&', start);
        String v = end < 0 ? url.substring(start) : url.substring(start, end);
        return YqtApiClient.isBlank(v) ? null : v.trim();
    }

    /**
     * OA 报文里的地址带 HTML 实体（getWFUrl 拼的是 &amp;），原样发出去浏览器会把
     * “amp;workitemID”当成参数名，参数全部失效。这里统一还原，并清掉字面量 null。
     */
    private static String cleanUrl(String url) {
        if (url == null) {
            return null;
        }
        String u = url.replace("&amp;", "&").replace("&#38;", "&");
        u = u.replace("=null&", "=&").replace("=null", "=");
        return u;
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }

    /**
     * 弹平报文：兼容 OaProcessApiDTO 数组（正常）与单对象（个别分支）。
     */
    private static List<JSONObject> unpack(String jsonStr) {
        List<JSONObject> list = new ArrayList<JSONObject>();
        if (YqtApiClient.isBlank(jsonStr)) {
            return list;
        }
        String text = jsonStr.trim();
        try {
            if (text.startsWith("[")) {
                JSONArray arr = JSON.parseArray(text);
                for (int i = 0; i < arr.size(); i++) {
                    Object o = arr.get(i);
                    if (o instanceof JSONObject) {
                        list.add((JSONObject) o);
                    }
                }
            } else {
                JSONObject jo = JSON.parseObject(text);
                if (jo != null) {
                    list.add(jo);
                }
            }
        } catch (Throwable t) {
            logger.warn("[YQT] 待办报文解析失败：" + t.getMessage());
        }
        return list;
    }

    /**
     * srcMsgId = 业务标识:唯一编码。
     *
     * <p>末尾的动作后缀不能省：一轻通按 srcMsgId 去重，push / done / revoke 用同一个 id
     * 会导致后两个动作被当成重复消息丢弃。</p>
     */
    private static String buildSrcMsgId(String workId, String taskId, String action) {
        String id = SRC_BIZ + ":TODO:" + (workId == null ? "" : workId) + ":" + (taskId == null ? "" : taskId)
                + ":" + action;
        if (id.length() > 200) {
            id = id.substring(id.length() - 200);
        }
        return id;
    }

    /** businessKey：一轻通要求同一 appId 下唯一，用"流程实例_工作项"最稳；三个动作必须一致 */
    private static String buildBusinessKey(String workId, String taskId) {
        String key = (workId == null ? "" : workId) + "_" + (taskId == null ? "" : taskId);
        if (key.length() > 200) {
            key = key.substring(key.length() - 200);
        }
        return key;
    }

    private static String buildContent(String taskName, String processType, String docNumber) {
        StringBuilder sb = new StringBuilder();
        if (!YqtApiClient.isBlank(docNumber)) {
            sb.append("单号：").append(docNumber);
        }
        if (!YqtApiClient.isBlank(processType)) {
            if (sb.length() > 0) {
                sb.append("，");
            }
            sb.append("流程：").append(processType);
        }
        if (!YqtApiClient.isBlank(taskName)) {
            if (sb.length() > 0) {
                sb.append("，");
            }
            sb.append("环节：").append(taskName);
        }
        return sb.toString();
    }

    /** 公共字段：应用与分类编码，全部走配置 */
    private void putCommonKeys(JSONObject body) {
        YqtApiClient.putIfNotBlank(body, "appId", api.dict(YqtApiClient.K_APP_ID));
        YqtApiClient.putIfNotBlank(body, "serviceCode", api.dict(YqtApiClient.K_SERVICE_CODE));
        YqtApiClient.putIfNotBlank(body, "catcode1st", api.dict(YqtApiClient.K_CATCODE_1ST));
    }
}
