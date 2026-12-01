package com.sgtz.icpro.plan.masterdata;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.eos.system.log.LogFactory;
import com.eos.system.logging.Logger;

/**
 * 主数据接收核心逻辑。
 *
 * <p>不依赖 JAX-RS，Servlet 入口（MasterDataReceiveServlet）与 REST 入口
 * （MasterDataReceiveInterface）共用这一份实现，避免两套报文处理逻辑分叉。</p>
 *
 * <p>报文外层：data / systemCode / modelCode / uuid / timestamp；
 * 返回：{"code":200|500,"msg":"...","data":[{"code":"","isSuccess":true,"errorMsg":""}]}</p>
 */
public class MasterDataReceiver {

    private static Logger logger = LogFactory.getLogger(MasterDataReceiver.class);

    /** 内部单位模型编码 */
    public static final String MODEL_ORG = "NEIBUDANWEI";
    /** 员工模型编码 */
    public static final String MODEL_EMP = "YUANGONG";

    /** 按层级从浅到深排序，保证父节点 ORGSEQ 先算出来 */
    private static final Comparator<String[]> LEVEL_ORDER = new Comparator<String[]>() {
        public int compare(String[] a, String[] b) {
            return Integer.parseInt(a[1]) - Integer.parseInt(b[1]);
        }
    };

    private MasterDataReceiver() {
    }

    public static String receiveOrg(String body) {
        return receive(body, MODEL_ORG);
    }

    public static String receiveEmployee(String body) {
        return receive(body, MODEL_EMP);
    }

    /**
     * 处理一批报文。
     *
     * @param body        原始 JSON 字符串
     * @param expectModel 期望的 modelCode
     * @return 返回给调用方的 JSON 字符串
     */
    public static String receive(String body, String expectModel) {
        if (MasterDataUtil.isBlank(body)) {
            return failAll("报文为空");
        }

        JSONObject root;
        try {
            root = JSON.parseObject(body);
        } catch (Throwable t) {
            logger.error("[MD-API] 报文解析失败：" + t.getMessage());
            return failAll("报文不是合法JSON：" + t.getMessage());
        }
        if (root == null) {
            return failAll("报文不是合法JSON");
        }

        String modelCode = MasterDataUtil.trim(root.getString("modelCode"));
        if (!expectModel.equals(modelCode)) {
            logger.warn("[MD-API] modelCode不匹配。期望=" + expectModel + "，实际=" + modelCode);
            return failAll("modelCode不匹配，期望" + expectModel + "，实际" + modelCode);
        }

        JSONArray data = root.getJSONArray("data");
        if (data == null || data.size() == 0) {
            logger.warn("[MD-API] 报文data为空。modelCode=" + modelCode);
            return failAll("报文data为空");
        }

        String systemCode = MasterDataUtil.trimToEmpty(root.getString("systemCode"));
        String batchUuid = MasterDataUtil.trimToEmpty(root.getString("uuid"));
        Object timestamp = root.get("timestamp");
        logger.info("[MD-API] 收到推送 systemCode=" + systemCode + " modelCode=" + modelCode
                + " batchUuid=" + batchUuid + " 共" + data.size() + "条");

        boolean isOrg = MODEL_ORG.equals(modelCode);
        JSONArray results = new JSONArray();
        // 元素为 [code, 层级]，层级用于回填 ORGSEQ 时按父先子后排序
        List<String[]> codes = new ArrayList<String[]>();
        int failCount = 0;

        for (int i = 0; i < data.size(); i++) {
            JSONObject item = data.getJSONObject(i);
            String code = item == null ? null : MasterDataUtil.trim(item.getString("code"));
            String err;
            if (item == null) {
                err = "报文记录为空";
            } else {
                // 报文时间戳在外层，透传给 Service 落 INVEST_PUSH_DATA_TIME
                item.put("timestamp", timestamp);
                try {
                    err = isOrg ? MasterDataOrgService.save(item) : MasterDataEmpService.save(item);
                } catch (Throwable t) {
                    logger.error("[MD-API] 记录[" + code + "]处理异常：" + t.getMessage(), t);
                    err = t.getMessage() == null ? t.getClass().getName() : t.getMessage();
                }
            }
            if (err != null) {
                failCount++;
            }
            logger.info("[MD-" + (isOrg ? "ORG" : "EMP") + "] code=" + code
                    + " isSuccess=" + (err == null) + (err == null ? "" : " errorMsg=" + err));
            results.add(resultItem(code, err));
            if (isOrg && !MasterDataUtil.isBlank(code)) {
                codes.add(new String[] { code,
                        String.valueOf(MasterDataUtil.levelOf(item.getString("orgPath"))) });
            }
        }

        // 单位必须整批落库后再回填上级 ORGID，避免父级尚未入库时把上级清空；
        // 之后再按层级从浅到深重建 ORGSEQ（平台格式 .ORGID.）
        if (isOrg) {
            for (int i = 0; i < codes.size(); i++) {
                MasterDataOrgService.refillParent(codes.get(i)[0]);
            }
            Collections.sort(codes, LEVEL_ORDER);
            for (int i = 0; i < codes.size(); i++) {
                MasterDataOrgService.refillOrgSeq(codes.get(i)[0]);
            }
        }

        JSONObject ret = new JSONObject();
        ret.put("code", Integer.valueOf(failCount == 0 ? 200 : 500));
        ret.put("msg", failCount == 0 ? "接收成功" : ("接收失败：" + failCount + "条处理失败"));
        ret.put("data", results);
        logger.info("[MD-API] 处理完成 modelCode=" + modelCode + " 共" + data.size()
                + "条，失败" + failCount + "条");
        return JSON.toJSONString(ret);
    }

    private static JSONObject resultItem(String code, String err) {
        JSONObject item = new JSONObject();
        item.put("code", code);
        item.put("isSuccess", Boolean.valueOf(err == null));
        item.put("errorMsg", err == null ? "操作成功" : err);
        return item;
    }

    private static String failAll(String msg) {
        JSONObject ret = new JSONObject();
        ret.put("code", Integer.valueOf(500));
        ret.put("msg", msg);
        ret.put("data", new JSONArray());
        return JSON.toJSONString(ret);
    }
}
