package com.example.cloud.app.masterdata.model;

import java.util.Date;

/**
 * 员工（对应 EOS 的 ORG_EMPLOYEE）。
 *
 * <p>USERID 与 LOGINNAME 存同一个值（主数据 loginName），这是本次改造的明确要求。</p>
 */
public class EmployeeRecord {

    public long empId;

    /** EMPCODE */
    public String code;
    /** EMPNAME / REALNAME */
    public String name;
    /** GENDER */
    public String gender;
    /** MOBILENO */
    public String mobile;
    /** OTEL */
    public String contactPhone;
    /** OEMAIL */
    public String email;

    /** USERID：登录账号，与 LOGINNAME 同值 */
    public String userId;
    /** LOGINNAME */
    public String loginName;

    /** STATUSCODE：01 在职 / 02 离职 / 03 退休 / 04 返聘 */
    public String statusCode;
    /** EMPSTATUS：on / leave / off */
    public String empStatus;
    /** DATACODE / DATASTATUS（数据状态） */
    public String dataCode;
    public String dataStatus;

    /** UNITCODE：单位代码（来自报文 unitCode） */
    public String unitCode;
    /** UNITNAME */
    public String unitName;
    /** ORGID：按 UNITCODE 查机构表得到 */
    public Long orgId;
    /** ORGNAME */
    public String orgName;
    /** POSICODE / POSINAME：主任职岗位冗余 */
    public String posiCode;
    public String posiName;

    public String recordUuid;
    public String tenantId;
    public Date lastModifyTime;
}
