package com.example.cloud.app.masterdata.store;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.example.cloud.app.masterdata.model.EmpOrgRecord;
import com.example.cloud.app.masterdata.model.EmployeeRecord;
import com.example.cloud.app.masterdata.model.OrgRecord;
import com.example.cloud.app.masterdata.model.TenureRecord;

/**
 * 主数据存储层：直接读写 MySQL 8.0 的四张表。
 *
 * <p>原实现是内存 ConcurrentHashMap，脱离数据库就能跑 Demo；改造成微服务后必须落库，
 * 否则多实例部署时各进程各存一份、重启即丢。表结构见
 * {@code src/main/resources/db/schema-mysql.sql}：</p>
 * <pre>
 *   ORG_ORGANIZATION  机构
 *   ORG_EMPLOYEE      员工
 *   ORG_EMP_TENURE    任职（按 empCode 全量覆盖）
 *   ORG_EMPORG        员工-机构关系（机构树里展示员工靠它，不是 ORG_EMPLOYEE.ORGID）
 *   INTEGRATED_SEQ    号段表，替代达梦的 CREATE SEQUENCE
 * </pre>
 *
 * <h3>主键从哪来</h3>
 * <p>达梦脚本里是 {@code CREATE SEQUENCE ... START WITH 100001}，MySQL 8 没有 sequence，
 * 这里用号段表 {@code INTEGRATED_SEQ} + {@code LAST_INSERT_ID(expr)} 实现：
 * {@code UPDATE ... SET SEQ_VAL = LAST_INSERT_ID(SEQ_VAL + 1)} 让自增与取值在同一条语句里完成，
 * 且 {@code LAST_INSERT_ID()} 是连接级的，不会串号。起点仍是 100001，
 * 与原内存版 {@code new AtomicLong(100000L).incrementAndGet()} 完全一致。</p>
 *
 * <p>本类所有方法都用参数化 SQL，不拼接外部字符串。</p>
 */
@Component
public class MasterDataStore {

    /** 号段名，与达梦的三个 SEQUENCE 一一对应 */
    private static final String SEQ_ORG = "ORG";
    private static final String SEQ_EMP = "EMP";
    private static final String SEQ_RZ = "RZ";

    private final JdbcTemplate jdbc;

    public MasterDataStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ 号段

    /**
     * 取下一个号段值（原子）。
     *
     * <p>{@code LAST_INSERT_ID(expr)} 会把 expr 记到当前连接上并返回它，
     * 因此 {@code UPDATE} 之后立刻 {@code SELECT LAST_INSERT_ID()} 拿到的就是本次自增后的值，
     * 中间不会被别的连接插进来。</p>
     */
    private long nextVal(String seqName) {
        int updated = jdbc.update(
                "UPDATE INTEGRATED_SEQ SET SEQ_VAL = LAST_INSERT_ID(SEQ_VAL + 1) WHERE SEQ_NAME = ?",
                seqName);
        if (updated == 0) {
            // 号段行丢失时自愈：先建行再取一次
            jdbc.update("INSERT INTO INTEGRATED_SEQ (SEQ_NAME, SEQ_VAL) VALUES (?, 100000) "
                    + "ON DUPLICATE KEY UPDATE SEQ_VAL = SEQ_VAL", seqName);
            jdbc.update(
                    "UPDATE INTEGRATED_SEQ SET SEQ_VAL = LAST_INSERT_ID(SEQ_VAL + 1) WHERE SEQ_NAME = ?",
                    seqName);
        }
        Long v = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return v == null ? 0L : v.longValue();
    }

    public long nextOrgId() {
        return nextVal(SEQ_ORG);
    }

    public long nextEmpId() {
        return nextVal(SEQ_EMP);
    }

    public long nextRzId() {
        return nextVal(SEQ_RZ);
    }

    // ------------------------------------------------------------------ 机构

    public OrgRecord findOrgByCode(String code) {
        if (code == null || code.trim().isEmpty()) {
            return null;
        }
        List<OrgRecord> list = jdbc.query(
                "SELECT * FROM ORG_ORGANIZATION WHERE ORGCODE = ? LIMIT 1", ORG_MAPPER, code.trim());
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * 按代码或名称查机构：代码命中优先，其次名称。
     *
     * <p>对应原命名 SQL {@code queryOrgIdByCode} 的
     * {@code ORDER BY CASE WHEN ORGCODE = ? THEN 0 ELSE 1 END}，
     * 只是这里拆成两条语句：先精确查代码，查不到再查名称，语义更直白。</p>
     */
    public OrgRecord findOrgByCodeOrName(String codeOrName) {
        if (codeOrName == null || codeOrName.trim().isEmpty()) {
            return null;
        }
        String v = codeOrName.trim();
        OrgRecord byCode = findOrgByCode(v);
        if (byCode != null) {
            return byCode;
        }
        List<OrgRecord> byName = jdbc.query(
                "SELECT * FROM ORG_ORGANIZATION WHERE ORGNAME = ? ORDER BY ORGID LIMIT 1", ORG_MAPPER, v);
        return byName.isEmpty() ? null : byName.get(0);
    }

    /** 按 ORGID 查机构（重建 ORGSEQ 时按父 ID 反查） */
    public OrgRecord findOrgById(long orgId) {
        List<OrgRecord> list = jdbc.query(
                "SELECT * FROM ORG_ORGANIZATION WHERE ORGID = ?", ORG_MAPPER, Long.valueOf(orgId));
        return list.isEmpty() ? null : list.get(0);
    }

    /** 按 code upsert（主键 ORGID 由调用方先 nextOrgId 得到） */
    public void saveOrg(OrgRecord org) {
        jdbc.update("INSERT INTO ORG_ORGANIZATION (ORGID, ORGCODE, ORGNAME, ORGJC, ORGSEQ, ORGLEVEL, "
                + "ORGTYPE, ORGZTYPE, ORGZDESC, ISVIRTUALORG, ISVIRTUALORGDESC, STATUS, STATUSDESC, "
                + "PORGCODE, PARENTMGMTORG, PARENTORGID, UNIFIEDCODE, PID_EQUITY, PID_CONSOLIDATE, "
                + "PID_REPORT_ORG, ORG_OWNED, RECORD_UUID, TENANT_ID, INVEST_PUSH_DATA_TIME) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) "
                + "ON DUPLICATE KEY UPDATE ORGCODE=VALUES(ORGCODE), ORGNAME=VALUES(ORGNAME), "
                + "ORGJC=VALUES(ORGJC), ORGSEQ=VALUES(ORGSEQ), ORGLEVEL=VALUES(ORGLEVEL), "
                + "ORGTYPE=VALUES(ORGTYPE), ORGZTYPE=VALUES(ORGZTYPE), ORGZDESC=VALUES(ORGZDESC), "
                + "ISVIRTUALORG=VALUES(ISVIRTUALORG), ISVIRTUALORGDESC=VALUES(ISVIRTUALORGDESC), "
                + "STATUS=VALUES(STATUS), STATUSDESC=VALUES(STATUSDESC), PORGCODE=VALUES(PORGCODE), "
                + "PARENTMGMTORG=VALUES(PARENTMGMTORG), PARENTORGID=VALUES(PARENTORGID), "
                + "UNIFIEDCODE=VALUES(UNIFIEDCODE), PID_EQUITY=VALUES(PID_EQUITY), "
                + "PID_CONSOLIDATE=VALUES(PID_CONSOLIDATE), PID_REPORT_ORG=VALUES(PID_REPORT_ORG), "
                + "ORG_OWNED=VALUES(ORG_OWNED), RECORD_UUID=VALUES(RECORD_UUID), "
                + "TENANT_ID=VALUES(TENANT_ID), INVEST_PUSH_DATA_TIME=VALUES(INVEST_PUSH_DATA_TIME)",
                Long.valueOf(org.orgId), org.code, org.name, org.shortName, org.seq, org.level,
                org.orgType, org.orgzType, org.orgzDesc, org.isVirtualOrg, org.isVirtualOrgDesc,
                org.status, org.statusDesc, org.porgCode, org.parentMgmtOrg, org.parentOrgId,
                org.unifiedCode, org.pidEquity, org.pidConsolidate, org.pidReportOrg, org.orgOwned,
                org.recordUuid, org.tenantId,
                org.pushTime == null ? null : new java.sql.Timestamp(org.pushTime.getTime()));
    }

    public Collection<OrgRecord> allOrgs() {
        return jdbc.query("SELECT * FROM ORG_ORGANIZATION ORDER BY ORGID", ORG_MAPPER);
    }

    // ------------------------------------------------------------------ 员工

    public EmployeeRecord findEmpByCode(String code) {
        if (code == null || code.trim().isEmpty()) {
            return null;
        }
        List<EmployeeRecord> list = jdbc.query(
                "SELECT * FROM ORG_EMPLOYEE WHERE EMPCODE = ? LIMIT 1", EMP_MAPPER, code.trim());
        return list.isEmpty() ? null : list.get(0);
    }

    public void saveEmp(EmployeeRecord emp) {
        jdbc.update("INSERT INTO ORG_EMPLOYEE (EMPID, EMPCODE, EMPNAME, GENDER, MOBILENO, OTEL, OEMAIL, "
                + "USERID, LOGINNAME, STATUSCODE, EMPSTATUS, DATACODE, DATASTATUS, UNITCODE, UNITNAME, "
                + "ORGID, ORGNAME, POSICODE, POSINAME, RECORD_UUID, TENANT_ID) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) "
                + "ON DUPLICATE KEY UPDATE EMPCODE=VALUES(EMPCODE), EMPNAME=VALUES(EMPNAME), "
                + "GENDER=VALUES(GENDER), MOBILENO=VALUES(MOBILENO), OTEL=VALUES(OTEL), "
                + "OEMAIL=VALUES(OEMAIL), USERID=VALUES(USERID), LOGINNAME=VALUES(LOGINNAME), "
                + "STATUSCODE=VALUES(STATUSCODE), EMPSTATUS=VALUES(EMPSTATUS), "
                + "DATACODE=VALUES(DATACODE), DATASTATUS=VALUES(DATASTATUS), "
                + "UNITCODE=VALUES(UNITCODE), UNITNAME=VALUES(UNITNAME), ORGID=VALUES(ORGID), "
                + "ORGNAME=VALUES(ORGNAME), POSICODE=VALUES(POSICODE), POSINAME=VALUES(POSINAME), "
                + "RECORD_UUID=VALUES(RECORD_UUID), TENANT_ID=VALUES(TENANT_ID)",
                Long.valueOf(emp.empId), emp.code, emp.name, emp.gender, emp.mobile, emp.contactPhone,
                emp.email, emp.userId, emp.loginName, emp.statusCode, emp.empStatus, emp.dataCode,
                emp.dataStatus, emp.unitCode, emp.unitName, emp.orgId, emp.orgName, emp.posiCode,
                emp.posiName, emp.recordUuid, emp.tenantId);
    }

    public Collection<EmployeeRecord> allEmps() {
        return jdbc.query("SELECT * FROM ORG_EMPLOYEE ORDER BY EMPID", EMP_MAPPER);
    }

    // ------------------------------------------------------------------ 任职

    public List<TenureRecord> tenuresOf(String empCode) {
        if (empCode == null || empCode.trim().isEmpty()) {
            return new ArrayList<TenureRecord>();
        }
        return jdbc.query("SELECT * FROM ORG_EMP_TENURE WHERE EMPCODE = ? ORDER BY RZID",
                TENURE_MAPPER, empCode.trim());
    }

    /**
     * 全量覆盖：先删该员工旧任职，再逐条插入。
     *
     * <p>两步必须在同一事务里，否则中途失败会变成"旧的删了、新的没插进去"。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void replaceTenures(String empCode, List<TenureRecord> rows) {
        String code = empCode == null ? null : empCode.trim();
        jdbc.update("DELETE FROM ORG_EMP_TENURE WHERE EMPCODE = ?", code);
        if (rows == null || rows.isEmpty()) {
            return;
        }
        List<Object[]> batch = new ArrayList<Object[]>(rows.size());
        for (TenureRecord t : rows) {
            batch.add(new Object[] {
                    Long.valueOf(t.rzId), t.empCode, t.rzCode, t.dataStatus, t.employmentType,
                    t.orgCode, t.orgName, t.deptCode, t.posiCode, t.posiName,
                    toSqlDate(t.startDate), toSqlDate(t.endDate), t.recordUuid, t.tenantId });
        }
        jdbc.batchUpdate("INSERT INTO ORG_EMP_TENURE (RZID, EMPCODE, RZCODE, DATASTATUS, EMPLOYMENTTYPE, "
                + "ORGCODE, ORGNAME, DEPTCODE, POSICODE, POSINAME, STARTDATE, ENDDATE, REF_ID, TENANT_ID) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)", batch);
    }

    /** empCode -> 任职列表，按 empCode 排序 */
    public Map<String, List<TenureRecord>> allTenures() {
        final Map<String, List<TenureRecord>> map = new LinkedHashMap<String, List<TenureRecord>>();
        jdbc.query("SELECT * FROM ORG_EMP_TENURE ORDER BY EMPCODE, RZID", (RowCallbackHandler) rs -> {
            TenureRecord t = TENURE_MAPPER.mapRow(rs, 0);
            List<TenureRecord> list = map.get(t.empCode);
            if (list == null) {
                list = new ArrayList<TenureRecord>();
                map.put(t.empCode, list);
            }
            list.add(t);
        });
        return map;
    }

    // ------------------------------------------------------- 员工-机构关系

    /** 写员工-机构关系（一人一条主机构，ISMAIN=y） */
    public void syncEmpOrg(long empId, long orgId, String tenantId) {
        jdbc.update("INSERT INTO ORG_EMPORG (EMPID, ORGID, ISMAIN, TENANT_ID) VALUES (?,?,?,?) "
                + "ON DUPLICATE KEY UPDATE ORGID=VALUES(ORGID), ISMAIN=VALUES(ISMAIN), "
                + "TENANT_ID=VALUES(TENANT_ID)",
                Long.valueOf(empId), Long.valueOf(orgId), "y", tenantId);
    }

    public Collection<EmpOrgRecord> allEmpOrgs() {
        return jdbc.query("SELECT EMPID, ORGID, ISMAIN, TENANT_ID FROM ORG_EMPORG ORDER BY EMPID",
                (rs, rowNum) -> {
                    EmpOrgRecord r = new EmpOrgRecord();
                    r.empId = rs.getLong("EMPID");
                    r.orgId = rs.getLong("ORGID");
                    r.isMain = rs.getString("ISMAIN");
                    r.tenantId = rs.getString("TENANT_ID");
                    return r;
                });
    }

    /**
     * 清空四张业务表（调试用）。
     *
     * <p>号段 {@code INTEGRATED_SEQ} 故意不重置，和原内存版 {@code clear()}
     * 只清四个 Map、不动 AtomicLong 的行为保持一致。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void clear() {
        jdbc.update("DELETE FROM ORG_EMP_TENURE");
        jdbc.update("DELETE FROM ORG_EMPORG");
        jdbc.update("DELETE FROM ORG_EMPLOYEE");
        jdbc.update("DELETE FROM ORG_ORGANIZATION");
    }

    // ------------------------------------------------------------------ 映射

    private static Date toSqlDate(String text) {
        if (text == null || text.trim().isEmpty()) {
            return null;
        }
        try {
            return Date.valueOf(text.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Integer getInteger(ResultSet rs, String col) throws SQLException {
        Object v = rs.getObject(col);
        return v == null ? null : Integer.valueOf(((Number) v).intValue());
    }

    private static Long getLongOrNull(ResultSet rs, String col) throws SQLException {
        Object v = rs.getObject(col);
        return v == null ? null : Long.valueOf(((Number) v).longValue());
    }

    private static java.util.Date getDate(ResultSet rs, String col) throws SQLException {
        java.sql.Timestamp ts = rs.getTimestamp(col);
        return ts == null ? null : new java.util.Date(ts.getTime());
    }

    private static String getDateString(ResultSet rs, String col) throws SQLException {
        Date d = rs.getDate(col);
        return d == null ? null : d.toString();
    }

    private static final RowMapper<OrgRecord> ORG_MAPPER = new RowMapper<OrgRecord>() {
        @Override
        public OrgRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
            OrgRecord o = new OrgRecord();
            o.orgId = rs.getLong("ORGID");
            o.code = rs.getString("ORGCODE");
            o.name = rs.getString("ORGNAME");
            o.shortName = rs.getString("ORGJC");
            o.seq = rs.getString("ORGSEQ");
            o.level = getInteger(rs, "ORGLEVEL");
            o.orgType = rs.getString("ORGTYPE");
            o.orgzType = rs.getString("ORGZTYPE");
            o.orgzDesc = rs.getString("ORGZDESC");
            o.isVirtualOrg = rs.getString("ISVIRTUALORG");
            o.isVirtualOrgDesc = rs.getString("ISVIRTUALORGDESC");
            o.status = rs.getString("STATUS");
            o.statusDesc = rs.getString("STATUSDESC");
            o.porgCode = rs.getString("PORGCODE");
            o.parentMgmtOrg = rs.getString("PARENTMGMTORG");
            o.parentOrgId = getLongOrNull(rs, "PARENTORGID");
            o.unifiedCode = rs.getString("UNIFIEDCODE");
            o.pidEquity = rs.getString("PID_EQUITY");
            o.pidConsolidate = rs.getString("PID_CONSOLIDATE");
            o.pidReportOrg = rs.getString("PID_REPORT_ORG");
            o.orgOwned = rs.getString("ORG_OWNED");
            o.recordUuid = rs.getString("RECORD_UUID");
            o.tenantId = rs.getString("TENANT_ID");
            o.pushTime = getDate(rs, "INVEST_PUSH_DATA_TIME");
            return o;
        }
    };

    private static final RowMapper<EmployeeRecord> EMP_MAPPER = new RowMapper<EmployeeRecord>() {
        @Override
        public EmployeeRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
            EmployeeRecord e = new EmployeeRecord();
            e.empId = rs.getLong("EMPID");
            e.code = rs.getString("EMPCODE");
            e.name = rs.getString("EMPNAME");
            e.gender = rs.getString("GENDER");
            e.mobile = rs.getString("MOBILENO");
            e.contactPhone = rs.getString("OTEL");
            e.email = rs.getString("OEMAIL");
            e.userId = rs.getString("USERID");
            e.loginName = rs.getString("LOGINNAME");
            e.statusCode = rs.getString("STATUSCODE");
            e.empStatus = rs.getString("EMPSTATUS");
            e.dataCode = rs.getString("DATACODE");
            e.dataStatus = rs.getString("DATASTATUS");
            e.unitCode = rs.getString("UNITCODE");
            e.unitName = rs.getString("UNITNAME");
            e.orgId = getLongOrNull(rs, "ORGID");
            e.orgName = rs.getString("ORGNAME");
            e.posiCode = rs.getString("POSICODE");
            e.posiName = rs.getString("POSINAME");
            e.recordUuid = rs.getString("RECORD_UUID");
            e.tenantId = rs.getString("TENANT_ID");
            e.lastModifyTime = getDate(rs, "LASTUPDATE");
            return e;
        }
    };

    private static final RowMapper<TenureRecord> TENURE_MAPPER = new RowMapper<TenureRecord>() {
        @Override
        public TenureRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
            TenureRecord t = new TenureRecord();
            t.rzId = rs.getLong("RZID");
            t.empCode = rs.getString("EMPCODE");
            t.rzCode = rs.getString("RZCODE");
            t.dataStatus = rs.getString("DATASTATUS");
            t.employmentType = rs.getString("EMPLOYMENTTYPE");
            t.orgCode = rs.getString("ORGCODE");
            t.orgName = rs.getString("ORGNAME");
            t.deptCode = rs.getString("DEPTCODE");
            t.posiCode = rs.getString("POSICODE");
            t.posiName = rs.getString("POSINAME");
            t.startDate = getDateString(rs, "STARTDATE");
            t.endDate = getDateString(rs, "ENDDATE");
            t.recordUuid = rs.getString("REF_ID");
            t.tenantId = rs.getString("TENANT_ID");
            return t;
        }
    };
}
