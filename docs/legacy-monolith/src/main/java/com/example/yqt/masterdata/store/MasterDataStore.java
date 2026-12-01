package com.example.yqt.masterdata.store;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.stereotype.Component;

import com.example.yqt.masterdata.model.EmpOrgRecord;
import com.example.yqt.masterdata.model.EmployeeRecord;
import com.example.yqt.masterdata.model.OrgRecord;
import com.example.yqt.masterdata.model.TenureRecord;

/**
 * 演示用的内存存储。
 *
 * <p>生产环境对应达梦数据库的 ORG_ORGANIZATION / ORG_EMPLOYEE / ORG_EMP_TENURE /
 * ORG_EMPORG 四张表；这里用内存 Map 还原同样的读写语义，方便脱离数据库直接运行 Demo。
 * 建表语句见 src/main/resources/sql/dm-schema.sql。</p>
 */
@Component
public class MasterDataStore {

    private final AtomicLong orgSeq = new AtomicLong(100000L);
    private final AtomicLong empSeq = new AtomicLong(100000L);
    private final AtomicLong rzSeq = new AtomicLong(100000L);

    /** code -> 机构 */
    private final Map<String, OrgRecord> orgByCode = new ConcurrentHashMap<String, OrgRecord>();
    /** empCode -> 员工 */
    private final Map<String, EmployeeRecord> empByCode = new ConcurrentHashMap<String, EmployeeRecord>();
    /** empCode -> 任职列表（全量覆盖） */
    private final Map<String, List<TenureRecord>> tenureByEmp = new ConcurrentHashMap<String, List<TenureRecord>>();
    /** empId -> 员工机构关系（一人一条主机构） */
    private final Map<Long, EmpOrgRecord> empOrgByEmpId = new ConcurrentHashMap<Long, EmpOrgRecord>();

    public long nextOrgId() {
        return orgSeq.incrementAndGet();
    }

    public long nextEmpId() {
        return empSeq.incrementAndGet();
    }

    public long nextRzId() {
        return rzSeq.incrementAndGet();
    }

    // ---------------- 机构 ----------------

    public OrgRecord findOrgByCode(String code) {
        return code == null ? null : orgByCode.get(code.trim());
    }

    /**
     * 按代码或名称查机构：代码命中优先，其次名称。
     * 对应原命名 SQL queryOrgIdByCode 的 ORDER BY CASE WHEN ORGCODE = ? THEN 0 ELSE 1 END。
     */
    public OrgRecord findOrgByCodeOrName(String codeOrName) {
        if (codeOrName == null || codeOrName.trim().isEmpty()) {
            return null;
        }
        String v = codeOrName.trim();
        OrgRecord byCode = orgByCode.get(v);
        if (byCode != null) {
            return byCode;
        }
        for (OrgRecord org : orgByCode.values()) {
            if (v.equals(org.name)) {
                return org;
            }
        }
        return null;
    }

    public void saveOrg(OrgRecord org) {
        orgByCode.put(org.code, org);
    }

    public Collection<OrgRecord> allOrgs() {
        return new ArrayList<OrgRecord>(orgByCode.values());
    }

    // ---------------- 员工 ----------------

    public EmployeeRecord findEmpByCode(String code) {
        return code == null ? null : empByCode.get(code.trim());
    }

    public void saveEmp(EmployeeRecord emp) {
        empByCode.put(emp.code, emp);
    }

    public Collection<EmployeeRecord> allEmps() {
        return new ArrayList<EmployeeRecord>(empByCode.values());
    }

    // ---------------- 任职 ----------------

    public List<TenureRecord> tenuresOf(String empCode) {
        List<TenureRecord> list = tenureByEmp.get(empCode);
        return list == null ? new ArrayList<TenureRecord>() : new ArrayList<TenureRecord>(list);
    }

    /** 全量覆盖：先清空该员工任职，再写入新的 */
    public void replaceTenures(String empCode, List<TenureRecord> rows) {
        tenureByEmp.put(empCode, new ArrayList<TenureRecord>(rows));
    }

    public Map<String, List<TenureRecord>> allTenures() {
        return new LinkedHashMap<String, List<TenureRecord>>(tenureByEmp);
    }

    // ---------------- 员工-机构关系 ----------------

    public void syncEmpOrg(long empId, long orgId, String tenantId) {
        EmpOrgRecord r = new EmpOrgRecord();
        r.empId = empId;
        r.orgId = orgId;
        r.isMain = "y";
        r.tenantId = tenantId;
        empOrgByEmpId.put(Long.valueOf(empId), r);
    }

    public Collection<EmpOrgRecord> allEmpOrgs() {
        return new ArrayList<EmpOrgRecord>(empOrgByEmpId.values());
    }

    public void clear() {
        orgByCode.clear();
        empByCode.clear();
        tenureByEmp.clear();
        empOrgByEmpId.clear();
    }
}
