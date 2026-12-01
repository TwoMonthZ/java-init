package com.example.cloud.app.masterdata.model;

/**
 * 员工-机构关系（对应 EOS 的 ORG_EMPORG）。
 *
 * <p>关键点：平台「组织机构树」展示员工读的是这张表，而不是 ORG_EMPLOYEE.ORGID。
 * 只写员工表会出现“员工列表能看到、机构树里查不到”。</p>
 */
public class EmpOrgRecord {

    public long orgId;
    public long empId;
    /** ISMAIN：y 主机构 */
    public String isMain;
    public String tenantId;
}
