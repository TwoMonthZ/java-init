package com.sgtz.icpro.plan.masterdata;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.eos.foundation.database.DatabaseExt;
import com.eos.system.log.LogFactory;
import com.eos.system.logging.Logger;

import commonj.sdo.DataObject;

/**
 * 主数据员工与任职落库。
 *
 * <p>员工主记录写 ORG_EMPLOYEE（按 EMPCODE upsert，主任职的单位/岗位冗余到主表）；
 * 任职按 EMPCODE 全量覆盖：先校验全部任职，校验通过后删除该员工的旧任职记录，
 * 再按最新报文逐条插入。</p>
 */
public class MasterDataEmpService {

	private static Logger logger = LogFactory.getLogger(MasterDataEmpService.class);

	/**
	 * 单条员工落库（含任职）。
	 *
	 * @return null 表示成功，非 null 为失败原因（可能包含多条任职的失败信息）
	 */
	public static String save(JSONObject emp) {
		String code = MasterDataUtil.trim(emp.getString("code"));
		if (MasterDataUtil.isBlank(code)) {
			return "员工代码[code]为空";
		}

		JSONArray renzhi = emp.getJSONArray("renzhi");
		JSONObject mainRz = pickMainTenure(renzhi);

		// 单位代码：优先取员工级 unitCode；报文没给则退回主任职的任职单位代码（orgFullName）
		String unitCode = MasterDataUtil.trim(emp.getString("unitCode"));
		if (MasterDataUtil.isBlank(unitCode) && mainRz != null) {
			unitCode = MasterDataUtil.trim(mainRz.getString("orgFullName"));
			if (MasterDataUtil.isBlank(unitCode)) {
				unitCode = MasterDataUtil.trim(mainRz.getString("unitCode"));
			}
		}

		// ORGID 一律按 unitCode 查机构表（ORGCODE 精确匹配优先，其次 ORGNAME）
		String orgId = MasterDataOrgService.queryOrgId(unitCode);
		String unitName = MasterDataOrgService.queryOrgName(unitCode);
		if (MasterDataUtil.isBlank(unitName)) {
			unitName = unitCode;
		}
		if (MasterDataUtil.isBlank(orgId)) {
			logger.warn("[MD-EMP] 员工[" + code + "]单位代码[" + unitCode + "]在机构表中不存在，ORGID 留空");
		}

		try {
			String dataStatus = MasterDataUtil.trim(emp.getString("dataStatus"));
			String employeeStatus = MasterDataUtil.trim(emp.getString("employeeStatus"));

			Map<String, Object> p = new HashMap<String, Object>();
			p.put("code", code);
			p.put("name", cut(MasterDataUtil.trim(emp.getString("name")), 60));
			p.put("gender", MasterDataUtil.trim(emp.getString("gender")));
			p.put("mobilePhone", cut(MasterDataUtil.trim(emp.getString("mobilePhone")), 30));
			p.put("contactPhone", cut(MasterDataUtil.trim(emp.getString("contactPhone")), 20));
			p.put("email", MasterDataUtil.trim(emp.getString("email")));
			p.put("statusCode", MasterDataUtil.empStatusCode(employeeStatus));
			p.put("empStatus", MasterDataUtil.empStatusValue(employeeStatus));
			String loginName = cut(MasterDataUtil.trim(emp.getString("loginName")), 50);
			p.put("loginName", loginName);
			// 平台登录账号与主数据登录名保持一致（USERID 列宽 30）
			p.put("userId", cut(loginName, 30));
			p.put("dataStatus", dataStatus);
			p.put("dataStatusDesc", MasterDataUtil.dataStatusDesc(dataStatus));
			p.put("unitCode", cut(unitCode, 32));
			p.put("unitName", cut(unitName, 255));
			p.put("orgId", orgId);
			p.put("orgName", cut(unitName, 255));
			p.put("posiCode", cut(mainRz == null ? null : MasterDataUtil.trim(mainRz.getString("jobPositionCode")), 12));
			p.put("posiName", cut(mainRz == null ? null : MasterDataUtil.trim(mainRz.getString("jobPositionName")), 255));
			p.put("recordUuid", MasterDataUtil.trim(emp.getString("uuid")));
			String tenantId = MasterDataUtil.tenantId();
			p.put("tenantId", tenantId);

			String empId = queryEmpId(code);
			if (MasterDataUtil.isBlank(empId)) {
				empId = MasterDataOrgService.nextId("selectNextEmpId");
				p.put("empId", empId);
				DatabaseExt.executeNamedSql("default", MasterDataUtil.NS + "insertEmp", p);
				logger.info("[MD-EMP] 新增员工 code=" + code + " empId=" + empId);
			} else {
				DatabaseExt.executeNamedSql("default", MasterDataUtil.NS + "updateEmp", p);
				logger.info("[MD-EMP] 更新员工 code=" + code + " empId=" + empId);
			}

			// 机构树里展示员工靠 ORG_EMPORG，不是 ORG_EMPLOYEE.ORGID，必须同步
			syncEmpOrg(empId, orgId, tenantId);
		} catch (Throwable t) {
			logger.error("[MD-EMP] 员工[" + code + "]落库失败：" + t.getMessage(), t);
			return "员工[" + code + "]落库失败：" + t.getMessage();
		}

		return saveTenures(code, renzhi);
	}

	/**
	 * 同步员工-机构关系（ORG_EMPORG）。
	 *
	 * <p>平台机构树的员工节点来自命名 SQL {@code select_orgemp}，它关联的是
	 * {@code ORG_EMPORG} 而不是 {@code ORG_EMPLOYEE.ORGID}；只写员工表的 ORGID
	 * 会导致“员工列表里看得到、机构树里查不到”。此处全量覆盖：先清旧关系，
	 * 再按当前 ORGID 插一条主机构（ISMAIN='y'）。</p>
	 */
	private static void syncEmpOrg(String empId, String orgId, String tenantId) {
		if (MasterDataUtil.isBlank(empId)) {
			return;
		}
		if (MasterDataUtil.isBlank(orgId)) {
			logger.warn("[MD-EMP] empId=" + empId + " 没有可用 ORGID，跳过 ORG_EMPORG 同步");
			return;
		}
		try {
			Map<String, Object> r = new HashMap<String, Object>();
			r.put("empId", empId);
			DatabaseExt.executeNamedSql("default", MasterDataUtil.NS + "deleteEmpOrgByEmpId", r);
			r.put("orgId", orgId);
			r.put("tenantId", tenantId);
			DatabaseExt.executeNamedSql("default", MasterDataUtil.NS + "insertEmpOrg", r);
		} catch (Throwable t) {
			logger.warn("[MD-EMP] empId=" + empId + " 同步 ORG_EMPORG 失败：" + t.getMessage());
		}
	}

	/**
	 * 任职全量覆盖：先校验全部任职，通过后删除该员工旧记录并逐条插入。
	 *
	 * <p>主数据约定：报文<b>不带 renzhi 字段</b>与<b>传空数组</b>同义，都表示
	 * 删除该员工的全部任职；只有带非空数组时才重建。</p>
	 *
	 * <p>任一条校验失败则整批不做变更，避免“删了却插不回去”。</p>
	 */
	private static String saveTenures(String empCode, JSONArray renzhi) {
		// 字段缺失 = 空数组，都按“清空全部任职”处理
		JSONArray items = renzhi == null ? new JSONArray() : renzhi;

		// 1. 先组装并校验
		List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
		StringBuilder errBuf = new StringBuilder();
		for (int i = 0; i < items.size(); i++) {
			JSONObject rz = items.getJSONObject(i);
			if (rz == null) {
				continue;
			}
			String rzCode = MasterDataUtil.trim(rz.getString("code"));
			if (MasterDataUtil.isBlank(rzCode)) {
				appendErr(errBuf, "第" + (i + 1) + "条任职代码[renzhi.code]为空");
				continue;
			}
			String rzOrgCode = MasterDataUtil.trim(rz.getString("orgFullName"));
			String rzOrgId = MasterDataOrgService.queryOrgId(rzOrgCode);
			if (MasterDataUtil.isBlank(rzOrgId)) {
				appendErr(errBuf, "任职[" + rzCode + "]的单位编码["
						+ MasterDataUtil.trimToEmpty(rzOrgCode) + "]在内部单位中不存在");
				continue;
			}
			rows.add(buildTenureParams(empCode, rz, rzCode, rzOrgCode));
		}
		if (errBuf.length() > 0) {
			return errBuf.toString();
		}

		// 2. 清空该员工旧任职
		try {
			Map<String, Object> del = new HashMap<String, Object>();
			del.put("empCode", empCode);
			DatabaseExt.executeNamedSql("default", MasterDataUtil.NS + "deleteTenureByEmpCode", del);
			logger.info("[MD-EMP] 已清除员工 " + empCode + " 的旧任职记录，准备重插 " + rows.size() + " 条");
		} catch (Throwable t) {
			logger.error("[MD-EMP] 员工[" + empCode + "]清除旧任职失败：" + t.getMessage(), t);
			return "员工[" + empCode + "]清除旧任职失败：" + t.getMessage();
		}

		// 3. 逐条插入
		for (int i = 0; i < rows.size(); i++) {
			Map<String, Object> p = rows.get(i);
			try {
				p.put("rzId", MasterDataOrgService.nextId("selectNextRzId"));
				DatabaseExt.executeNamedSql("default", MasterDataUtil.NS + "insertTenure", p);
				logger.info("[MD-EMP] 新增任职 empCode=" + empCode + " rzCode=" + p.get("rzCode"));
			} catch (Throwable t) {
				logger.error("[MD-EMP] 任职[" + empCode + "/" + p.get("rzCode") + "]插入失败：" + t.getMessage(), t);
				appendErr(errBuf, "任职[" + p.get("rzCode") + "]插入失败：" + t.getMessage());
			}
		}
		return errBuf.length() == 0 ? null : errBuf.toString();
	}

	/** 组装任职插入参数（不含主键） */
	private static Map<String, Object> buildTenureParams(String empCode, JSONObject rz,
			String rzCode, String rzOrgCode) {
		String rzOrgName = MasterDataOrgService.queryOrgName(rzOrgCode);

		Map<String, Object> p = new HashMap<String, Object>();
		p.put("empCode", empCode);
		p.put("rzCode", cut(rzCode, 30));
		p.put("dataStatus", MasterDataUtil.trim(rz.getString("dataStatus")));
		p.put("employmentType", MasterDataUtil.trim(rz.getString("employmentType")));
		p.put("rzOrgCode", cut(rzOrgCode, 32));
		p.put("rzOrgName", cut(MasterDataUtil.isBlank(rzOrgName) ? rzOrgCode : rzOrgName, 500));
		p.put("deptCode", cut(MasterDataUtil.trim(rz.getString("department")), 32));
		p.put("posiCode", cut(MasterDataUtil.trim(rz.getString("jobPositionCode")), 12));
		p.put("posiName", cut(MasterDataUtil.trim(rz.getString("jobPositionName")), 255));
		p.put("startDate", MasterDataUtil.dateString(rz.getString("startDate")));
		p.put("endDate", MasterDataUtil.dateString(rz.getString("endDate")));
		p.put("recordUuid", MasterDataUtil.trim(rz.getString("uuid")));
		p.put("tenantId", MasterDataUtil.tenantId());
		return p;
	}

	private static void appendErr(StringBuilder buf, String msg) {
		if (buf.length() > 0) {
			buf.append("；");
		}
		buf.append(msg);
	}

	/** 主任职优先取任职类型=1，否则取第一条 */
	private static JSONObject pickMainTenure(JSONArray renzhi) {
		if (renzhi == null || renzhi.size() == 0) {
			return null;
		}
		JSONObject first = null;
		for (int i = 0; i < renzhi.size(); i++) {
			JSONObject rz = renzhi.getJSONObject(i);
			if (rz == null) {
				continue;
			}
			if (first == null) {
				first = rz;
			}
			if ("1".equals(MasterDataUtil.trim(rz.getString("employmentType")))) {
				return rz;
			}
		}
		return first;
	}

	private static String queryEmpId(String code) {
		Map<String, Object> p = new HashMap<String, Object>();
		p.put("code", code);
		Object[] rows = DatabaseExt.queryByNamedSql("default", MasterDataUtil.NS + "queryEmpByCode", p);
		if (rows == null || rows.length == 0) {
			return null;
		}
		return ((DataObject) rows[0]).getString(0);
	}

	/** 按目标列宽截断，避免超出列长度导致整条失败 */
	private static String cut(String s, int maxLen) {
		if (s == null) {
			return null;
		}
		return s.length() > maxLen ? s.substring(0, maxLen) : s;
	}
}
