package com.sgtz.icpro.plan.masterdata;

import java.util.HashMap;
import java.util.Map;

import com.alibaba.fastjson.JSONObject;
import com.eos.foundation.database.DatabaseExt;
import com.eos.system.log.LogFactory;
import com.eos.system.logging.Logger;

import commonj.sdo.DataObject;

/**
 * 主数据内部单位落库（ORG_ORGANIZATION）。
 *
 * <p>按 code 做 upsert：命中则更新主数据字段，未命中则用序列生成 ORGID 新增。
 * 上级字段 PORGCODE / PARENTMGMTORG 先存代码，整批落库后再由
 * {@link #refillParent(String)} 回填 PARENTORGID。</p>
 */
public class MasterDataOrgService {

	private static Logger logger = LogFactory.getLogger(MasterDataOrgService.class);

	/**
	 * 单条内部单位落库。
	 *
	 * @return null 表示成功，非 null 为失败原因
	 */
	public static String save(JSONObject org) {
		String code = MasterDataUtil.trim(org.getString("code"));
		if (MasterDataUtil.isBlank(code)) {
			return "单位代码[code]为空";
		}
		try {
			String orgPath = MasterDataUtil.trim(org.getString("orgPath"));
			String dataStatus = MasterDataUtil.trim(org.getString("dataStatus"));
			String parentMgmtOrg = MasterDataUtil.trim(org.getString("parentMgmtOrg"));
			String orgType = MasterDataUtil.trim(org.getString("orgType"));
			String isVirtualOrg = MasterDataUtil.trim(org.getString("isVirtualOrg"));
			String orgName = MasterDataUtil.trim(org.getString("orgFullName"));
			if (MasterDataUtil.isBlank(orgName)) {
				// 名称缺省时用代码兜底，避免 ORGNAME 为空影响列表展示
				orgName = code;
			}

			String statusCode = MasterDataUtil.statusCode(dataStatus);
			String yesNo = MasterDataUtil.yesNoCode(isVirtualOrg);

			Map<String, Object> p = new HashMap<String, Object>();
			p.put("code", code);
			p.put("orgName", orgName);
			p.put("orgShortName", MasterDataUtil.trim(org.getString("orgShortName")));
			p.put("orgLevel", Integer.valueOf(MasterDataUtil.levelOf(orgPath)));
			p.put("orgType", MasterDataUtil.platformOrgType(orgType));
			p.put("orgzType", MasterDataUtil.orgzTypeCode(orgType));
			p.put("orgzDesc", MasterDataUtil.orgzDesc(orgType));
			p.put("isVirtualOrg", yesNo);
			p.put("isVirtualOrgDesc", MasterDataUtil.yesNoDescOf(yesNo));
			p.put("orgOwned", MasterDataUtil.trim(org.getString("orgOwned")));
			p.put("parentMgmtOrg", parentMgmtOrg);
			p.put("unifiedCode", MasterDataUtil.trim(org.getString("unifiedCode")));
			p.put("pidEquity", MasterDataUtil.trim(org.getString("pidEquity")));
			p.put("pidConsolidate", MasterDataUtil.trim(org.getString("pidConsolidate")));
			p.put("pidReportOrg", MasterDataUtil.trim(org.getString("pidReportOrg")));
			p.put("dataStatus", statusCode);
			p.put("dataStatusDesc", MasterDataUtil.statusDescOf(statusCode));
			p.put("recordUuid", MasterDataUtil.trim(org.getString("uuid")));
			p.put("pushTime", MasterDataUtil.pushTime(org.get("timestamp")));
			p.put("tenantId", MasterDataUtil.tenantId());

			String orgId = queryOrgId(code);
			if (MasterDataUtil.isBlank(orgId)) {
				String newId = nextId("selectNextOrgId");
				p.put("orgId", newId);
				DatabaseExt.executeNamedSql("default", MasterDataUtil.NS + "insertOrg", p);
				logger.info("[MD-ORG] 新增单位 code=" + code + " orgId=" + newId);
			} else {
				DatabaseExt.executeNamedSql("default", MasterDataUtil.NS + "updateOrg", p);
				logger.info("[MD-ORG] 更新单位 code=" + code + " orgId=" + orgId);
			}
			return null;
		} catch (Throwable t) {
			logger.error("[MD-ORG] 单位[" + code + "]落库失败：" + t.getMessage(), t);
			return "单位[" + code + "]落库失败：" + t.getMessage();
		}
	}

	/**
	 * 回填 PARENTORGID：按 PORGCODE 找父级 ORGID。
	 * 必须在整批单位落库完成后调用，否则父级没入库会把上级清空。
	 */
	public static void refillParent(String code) {
		if (MasterDataUtil.isBlank(code)) {
			return;
		}
		try {
			Map<String, Object> p = new HashMap<String, Object>();
			p.put("code", code);
			DatabaseExt.executeNamedSql("default", MasterDataUtil.NS + "updateOrgParent", p);
		} catch (Throwable t) {
			logger.warn("[MD-ORG] 单位[" + code + "]回填上级失败：" + t.getMessage());
		}
	}

	/**
	 * 重建 ORGSEQ，平台格式为 .ORGID.（如 .999.1001.）。
	 * 必须在上级回填完成、按层级从浅到深调用，否则子节点会拿到父级旧值。
	 */
	public static void refillOrgSeq(String code) {
		if (MasterDataUtil.isBlank(code)) {
			return;
		}
		try {
			Map<String, Object> p = new HashMap<String, Object>();
			p.put("code", code);
			// 两条都执行：根节点走 root 语句，子节点走 updateOrgSeq
			DatabaseExt.executeNamedSql("default", MasterDataUtil.NS + "updateOrgSeqRoot", p);
			DatabaseExt.executeNamedSql("default", MasterDataUtil.NS + "updateOrgSeq", p);
		} catch (Throwable t) {
			logger.warn("[MD-ORG] 单位[" + code + "]重建ORGSEQ失败：" + t.getMessage());
		}
	}

	/** 按代码或名称查 ORGID，兼容主数据传单位名称的情况（员工/任职反查用） */
	public static String queryOrgId(String codeOrName) {
		if (MasterDataUtil.isBlank(codeOrName)) {
			return null;
		}
		Map<String, Object> p = new HashMap<String, Object>();
		p.put("code", codeOrName.trim());
		Object[] rows = DatabaseExt.queryByNamedSql("default", MasterDataUtil.NS + "queryOrgIdByCode", p);
		if (rows == null || rows.length == 0) {
			return null;
		}
		return ((DataObject) rows[0]).getString(0);
	}

	/** 按代码或名称查单位名称 */
	public static String queryOrgName(String codeOrName) {
		DataObject row = queryOrg(codeOrName);
		// queryOrgByCode 的列序：ORGID, ORGCODE, ORGNAME
		return row == null ? null : row.getString(2);
	}

	private static DataObject queryOrg(String codeOrName) {
		if (MasterDataUtil.isBlank(codeOrName)) {
			return null;
		}
		Map<String, Object> p = new HashMap<String, Object>();
		p.put("code", codeOrName.trim());
		Object[] rows = DatabaseExt.queryByNamedSql("default", MasterDataUtil.NS + "queryOrgByCode", p);
		if (rows == null || rows.length == 0) {
			return null;
		}
		return (DataObject) rows[0];
	}

	/** 取序列下一值 */
	static String nextId(String sqlId) {
		Object[] rows = DatabaseExt.queryByNamedSql("default", MasterDataUtil.NS + sqlId,
				new HashMap<String, Object>());
		if (rows == null || rows.length == 0) {
			throw new RuntimeException("取序列失败：" + sqlId);
		}
		return ((DataObject) rows[0]).getString(0);
	}
}
