package com.example.cloud.app.masterdata.model;

import java.util.Date;

/**
 * 组织机构（对应 EOS 的 ORG_ORGANIZATION）。
 *
 * <p>字段名与平台列名一一对应，便于和数据库脚本对照。</p>
 */
public class OrgRecord {

    public long orgId;

    /** ORGCODE */
    public String code;
    /** ORGNAME */
    public String name;
    /** ORGJC */
    public String shortName;
    /** ORGSEQ，平台格式 .ORGID. 或 .父ORGID.自己ORGID. */
    public String seq;
    /** ORGLEVEL */
    public Integer level;
    /** ORGTYPE（COF_ORGTYPE：company / department / virtual_org） */
    public String orgType;
    /** ORGZTYPE（主数据单位性质编码） */
    public String orgzType;
    /** ORGZDESC */
    public String orgzDesc;
    /** ISVIRTUALORG：01 是 / 02 否 */
    public String isVirtualOrg;
    /** ISVIRTUALORGDESC */
    public String isVirtualOrgDesc;
    /** STATUS：01 正常 / 02 注销 */
    public String status;
    /** STATUSDESC */
    public String statusDesc;

    /** PORGCODE：上级管理组织代码（主数据 parentMgmtOrg） */
    public String porgCode;
    /** PARENTMGMTORG */
    public String parentMgmtOrg;
    /** PARENTORGID：按 PORGCODE 回填的父节点 ORGID */
    public Long parentOrgId;

    public String unifiedCode;
    public String pidEquity;
    public String pidConsolidate;
    public String pidReportOrg;
    public String orgOwned;

    public String recordUuid;
    public String tenantId;
    public Date pushTime;
}
