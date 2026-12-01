package com.example.cloud.app.masterdata;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.example.cloud.app.masterdata.model.EmployeeRecord;
import com.example.cloud.app.masterdata.model.OrgRecord;
import com.example.cloud.app.masterdata.model.TenureRecord;
import com.example.cloud.app.masterdata.store.MasterDataStore;

/**
 * 员工与任职落库（对应 EOS 版 MasterDataEmpService）。
 *
 * <p>三条关键规则：</p>
 * <ol>
 *   <li>ORGID 一律按 unitCode 查机构表：员工级 unitCode 优先，其次主任职的任职单位代码；</li>
 *   <li>USERID 与 LOGINNAME 都写 loginName（USERID 列宽 30，超长截断）；</li>
 *   <li>任职按 empCode 全量覆盖；报文<b>不带 renzhi 与传空数组同义，都清空</b>。</li>
 * </ol>
 */
@Service
public class MasterDataEmpService {

    private static final Logger logger = LoggerFactory.getLogger(MasterDataEmpService.class);

    private final MasterDataStore store;

    /**
     * 机构反查（带两级缓存）。
     *
     * <p>一批员工报文里会有成百上千条记录反复按同一个单位代码查机构，
     * 走缓存比每次 {@code SELECT} 划算得多。</p>
     */
    private final MasterDataOrgService orgService;

    public MasterDataEmpService(MasterDataStore store, MasterDataOrgService orgService) {
        this.store = store;
        this.orgService = orgService;
    }

    /**
     * @return null 表示成功，非 null 为失败原因（可能包含多条任职的失败信息）
     */
    public String save(JSONObject emp) {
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

        // ORGID 一律按 unitCode 查机构表（代码精确匹配优先，其次名称）
        OrgRecord org = orgService.findOrg(unitCode);
        Long orgId = org == null ? null : Long.valueOf(org.orgId);
        String unitName = org == null ? unitCode : org.name;
        if (MasterDataUtil.isBlank(unitName)) {
            unitName = unitCode;
        }
        if (orgId == null) {
            logger.warn("[MD-EMP] 员工[{}]单位代码[{}]在机构表中不存在，ORGID 留空", code, unitCode);
        }

        try {
            String dataStatus = MasterDataUtil.trim(emp.getString("dataStatus"));
            String employeeStatus = MasterDataUtil.trim(emp.getString("employeeStatus"));

            EmployeeRecord exists = store.findEmpByCode(code);
            EmployeeRecord rec = exists != null ? exists : new EmployeeRecord();
            if (exists == null) {
                rec.empId = store.nextEmpId();
            }

            rec.code = code;
            rec.name = MasterDataUtil.cut(MasterDataUtil.trim(emp.getString("name")), 60);
            rec.gender = MasterDataUtil.trim(emp.getString("gender"));
            rec.mobile = MasterDataUtil.cut(MasterDataUtil.trim(emp.getString("mobilePhone")), 30);
            rec.contactPhone = MasterDataUtil.cut(MasterDataUtil.trim(emp.getString("contactPhone")), 20);
            rec.email = MasterDataUtil.trim(emp.getString("email"));
            rec.statusCode = MasterDataUtil.empStatusCode(employeeStatus);
            rec.empStatus = MasterDataUtil.empStatusValue(employeeStatus);

            String loginName = MasterDataUtil.cut(MasterDataUtil.trim(emp.getString("loginName")), 50);
            rec.loginName = loginName;
            // 平台登录账号与主数据登录名保持一致（USERID 列宽 30）
            rec.userId = MasterDataUtil.cut(loginName, 30);

            rec.dataCode = dataStatus;
            rec.dataStatus = MasterDataUtil.dataStatusDesc(dataStatus);

            // 单位解析不到时保留原值，避免把已有归属清空（对应 SQL 的 COALESCE 写法）
            if (!MasterDataUtil.isBlank(unitCode)) {
                rec.unitCode = MasterDataUtil.cut(unitCode, 32);
            }
            if (!MasterDataUtil.isBlank(unitName)) {
                rec.unitName = MasterDataUtil.cut(unitName, 255);
            }
            if (orgId != null) {
                rec.orgId = orgId;
                rec.orgName = MasterDataUtil.cut(unitName, 255);
            }
            rec.posiCode = MasterDataUtil.cut(
                    mainRz == null ? null : MasterDataUtil.trim(mainRz.getString("jobPositionCode")), 12);
            rec.posiName = MasterDataUtil.cut(
                    mainRz == null ? null : MasterDataUtil.trim(mainRz.getString("jobPositionName")), 255);

            rec.recordUuid = MasterDataUtil.trim(emp.getString("uuid"));
            rec.tenantId = MasterDataUtil.DEFAULT_TENANT;

            store.saveEmp(rec);
            logger.info("[MD-EMP] {} 员工 code={} empId={}", exists == null ? "新增" : "更新", code, rec.empId);

            // 机构树里展示员工靠 ORG_EMPORG，不是 ORG_EMPLOYEE.ORGID，必须同步
            syncEmpOrg(rec.empId, rec.orgId, rec.tenantId);
        } catch (Throwable t) {
            logger.error("[MD-EMP] 员工[{}]落库失败", code, t);
            return "员工[" + code + "]落库失败：" + t.getMessage();
        }

        return saveTenures(code, renzhi);
    }

    /**
     * 同步员工-机构关系（ORG_EMPORG）。
     *
     * <p>平台机构树的员工节点来自 select_orgemp，它关联的是 ORG_EMPORG 而不是
     * ORG_EMPLOYEE.ORGID；只写员工表的 ORGID 会出现“员工列表能看到、机构树里查不到”。
     * 此处全量覆盖：按当前 ORGID 重建一条主机构（ISMAIN=y），ORGID 为空时跳过。</p>
     */
    private void syncEmpOrg(long empId, Long orgId, String tenantId) {
        if (orgId == null) {
            logger.warn("[MD-EMP] empId={} 没有可用 ORGID，跳过 ORG_EMPORG 同步", empId);
            return;
        }
        store.syncEmpOrg(empId, orgId.longValue(), tenantId);
    }

    /**
     * 任职全量覆盖：先校验全部任职，通过后删除该员工旧记录并逐条插入。
     *
     * <p>主数据约定：报文<b>不带 renzhi 字段</b>与<b>传空数组</b>同义，都表示删除该员工的
     * 全部任职；只有带非空数组时才重建。任一条校验失败则整批不做变更，避免“删了却插不回去”。</p>
     */
    private String saveTenures(String empCode, JSONArray renzhi) {
        // 字段缺失 = 空数组，都按“清空全部任职”处理
        JSONArray items = renzhi == null ? new JSONArray() : renzhi;

        List<TenureRecord> rows = new ArrayList<TenureRecord>();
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
            OrgRecord rzOrg = orgService.findOrg(rzOrgCode);
            if (rzOrg == null) {
                appendErr(errBuf, "任职[" + rzCode + "]的单位编码["
                        + MasterDataUtil.trimToEmpty(rzOrgCode) + "]在内部单位中不存在");
                continue;
            }
            rows.add(buildTenure(empCode, rz, rzCode, rzOrgCode, rzOrg));
        }
        if (errBuf.length() > 0) {
            return errBuf.toString();
        }

        store.replaceTenures(empCode, rows);
        logger.info("[MD-EMP] 员工 {} 任职全量覆盖，共 {} 条", empCode, rows.size());
        return null;
    }

    private TenureRecord buildTenure(String empCode, JSONObject rz, String rzCode,
                                     String rzOrgCode, OrgRecord rzOrg) {
        TenureRecord t = new TenureRecord();
        t.rzId = store.nextRzId();
        t.empCode = empCode;
        t.rzCode = MasterDataUtil.cut(rzCode, 30);
        t.dataStatus = MasterDataUtil.trim(rz.getString("dataStatus"));
        t.employmentType = MasterDataUtil.trim(rz.getString("employmentType"));
        t.orgCode = MasterDataUtil.cut(rzOrgCode, 32);
        t.orgName = MasterDataUtil.cut(rzOrg.name, 500);
        t.deptCode = MasterDataUtil.cut(MasterDataUtil.trim(rz.getString("department")), 32);
        t.posiCode = MasterDataUtil.cut(MasterDataUtil.trim(rz.getString("jobPositionCode")), 12);
        t.posiName = MasterDataUtil.cut(MasterDataUtil.trim(rz.getString("jobPositionName")), 255);
        t.startDate = MasterDataUtil.dateString(rz.getString("startDate"));
        t.endDate = MasterDataUtil.dateString(rz.getString("endDate"));
        t.recordUuid = MasterDataUtil.trim(rz.getString("uuid"));
        t.tenantId = MasterDataUtil.DEFAULT_TENANT;
        return t;
    }

    /** 主任职：employmentType=1 的第一条；没有则取第一条 */
    private JSONObject pickMainTenure(JSONArray renzhi) {
        if (renzhi == null || renzhi.isEmpty()) {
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

    private void appendErr(StringBuilder buf, String msg) {
        if (buf.length() > 0) {
            buf.append("；");
        }
        buf.append(msg);
    }

    /** 便于调试：按员工代码查任职 */
    public List<TenureRecord> tenuresOf(String empCode) {
        return store.tenuresOf(empCode);
    }

    /** 便于调试：机构列表（代码 -> 名称） */
    public Map<String, String> orgIndex() {
        Map<String, String> m = new HashMap<String, String>();
        for (OrgRecord o : store.allOrgs()) {
            m.put(o.code, o.name);
        }
        return m;
    }
}
