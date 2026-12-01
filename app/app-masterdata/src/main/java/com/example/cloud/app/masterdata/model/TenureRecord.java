package com.example.cloud.app.masterdata.model;

/**
 * 任职（对应本次新建的 ORG_EMP_TENURE）。
 *
 * <p>按 empCode 全量覆盖：推送一次即代表该员工当前的全部任职。</p>
 */
public class TenureRecord {

    public long rzId;

    public String empCode;
    /** RZCODE：任职代码，同一员工内唯一 */
    public String rzCode;
    /** DATASTATUS：E / F（原样保留） */
    public String dataStatus;
    /** EMPLOYMENTTYPE：1 主任职 / 2 兼职 / 3 挂职 / 4 委派 / 5 借调 */
    public String employmentType;

    /** ORGCODE：任职单位代码 */
    public String orgCode;
    /** ORGNAME：任职单位名称（查机构表得到） */
    public String orgName;
    /** DEPTCODE：任职部门代码 */
    public String deptCode;

    public String posiCode;
    public String posiName;
    /** yyyy-MM-dd */
    public String startDate;
    public String endDate;

    public String recordUuid;
    public String tenantId;
}
