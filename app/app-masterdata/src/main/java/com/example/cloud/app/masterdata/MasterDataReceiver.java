package com.example.cloud.app.masterdata;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

/**
 * 主数据接收核心逻辑（EOS 版 MasterDataReceiver 的等价实现）。
 *
 * <p>报文外层：data / systemCode / modelCode / uuid / timestamp；
 * 返回：{"code":200|500,"msg":"...","data":[{"code":"","isSuccess":true,"errorMsg":""}]}</p>
 *
 * <p>逐条处理、互不影响：单条失败只影响该条的 isSuccess，整批 code 由是否存在失败决定。</p>
 */
@Service
public class MasterDataReceiver {

    private static final Logger logger = LoggerFactory.getLogger(MasterDataReceiver.class);

    /** 内部单位模型编码 */
    public static final String MODEL_ORG = "NEIBUDANWEI";
    /** 员工模型编码 */
    public static final String MODEL_EMP = "YUANGONG";

    /** 按层级从浅到深排序，保证父节点 ORGSEQ 先算出来 */
    private static final Comparator<String[]> LEVEL_ORDER = new Comparator<String[]>() {
        @Override
        public int compare(String[] a, String[] b) {
            return Integer.parseInt(a[1]) - Integer.parseInt(b[1]);
        }
    };

    private final MasterDataOrgService orgService;
    private final MasterDataEmpService empService;

    public MasterDataReceiver(MasterDataOrgService orgService, MasterDataEmpService empService) {
        this.orgService = orgService;
        this.empService = empService;
    }

    public String receiveOrg(String body) {
        return receive(body, MODEL_ORG);
    }

    public String receiveEmployee(String body) {
        return receive(body, MODEL_EMP);
    }

    /**
     * 处理一批报文。
     *
     * @param body        原始 JSON 字符串
     * @param expectModel 期望的 modelCode
     * @return 返回给调用方的 JSON 字符串
     */
    public String receive(String body, String expectModel) {
        if (MasterDataUtil.isBlank(body)) {
            return failAll("报文为空");
        }

        JSONObject root;
        try {
            root = JSON.parseObject(body);
        } catch (Throwable t) {
            logger.error("[MD-API] 报文解析失败：{}", t.getMessage());
            return failAll("报文不是合法JSON：" + t.getMessage());
        }
        if (root == null) {
            return failAll("报文不是合法JSON");
        }

        String modelCode = MasterDataUtil.trim(root.getString("modelCode"));
        if (!expectModel.equals(modelCode)) {
            logger.warn("[MD-API] modelCode不匹配。期望={}，实际={}", expectModel, modelCode);
            return failAll("modelCode不匹配，期望" + expectModel + "，实际" + modelCode);
        }

        JSONArray data = root.getJSONArray("data");
        if (data == null || data.isEmpty()) {
            logger.warn("[MD-API] 报文data为空。modelCode={}", modelCode);
            return failAll("报文data为空");
        }

        String systemCode = MasterDataUtil.trimToEmpty(root.getString("systemCode"));
        String batchUuid = MasterDataUtil.trimToEmpty(root.getString("uuid"));
        Object timestamp = root.get("timestamp");
        logger.info("[MD-API] 收到推送 systemCode={} modelCode={} batchUuid={} 共{}条",
                systemCode, modelCode, batchUuid, data.size());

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
                    err = isOrg ? orgService.save(item) : empService.save(item);
                } catch (Throwable t) {
                    logger.error("[MD-API] 记录[{}]处理异常", code, t);
                    err = t.getMessage() == null ? t.getClass().getName() : t.getMessage();
                }
            }
            if (err != null) {
                failCount++;
            }
            logger.info("[MD-{}] code={} isSuccess={}{}", isOrg ? "ORG" : "EMP", code,
                    err == null, err == null ? "" : " errorMsg=" + err);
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
                orgService.refillParent(codes.get(i)[0]);
            }
            Collections.sort(codes, LEVEL_ORDER);
            for (int i = 0; i < codes.size(); i++) {
                orgService.refillOrgSeq(codes.get(i)[0]);
            }
            // 本批机构已全部落库并回填完成，统一失效一次机构缓存：
            // 逐条失效会打出 N 次 Redis DEL + 广播，且批内数据本就要求全部刷新
            orgService.evictOrgCache();
        }

        JSONObject ret = new JSONObject();
        ret.put("code", Integer.valueOf(failCount == 0 ? 200 : 500));
        ret.put("msg", failCount == 0 ? "接收成功" : ("接收失败：" + failCount + "条处理失败"));
        ret.put("data", results);
        logger.info("[MD-API] 处理完成 modelCode={} 共{}条，失败{}条", modelCode, data.size(), failCount);
        return JSON.toJSONString(ret);
    }

    private JSONObject resultItem(String code, String err) {
        JSONObject item = new JSONObject();
        item.put("code", code);
        item.put("isSuccess", Boolean.valueOf(err == null));
        item.put("errorMsg", err == null ? "操作成功" : err);
        return item;
    }

    private String failAll(String msg) {
        JSONObject ret = new JSONObject();
        ret.put("code", Integer.valueOf(500));
        ret.put("msg", msg);
        ret.put("data", new JSONArray());
        return JSON.toJSONString(ret);
    }
}
