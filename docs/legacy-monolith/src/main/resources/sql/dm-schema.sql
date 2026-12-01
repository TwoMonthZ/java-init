-- ============================================================================
-- 主数据接收接口依赖的库表脚本（达梦 DM8，按项目实际表结构整理）
--
-- 已有表（EOS 平台自带）：ORG_ORGANIZATION、ORG_EMPLOYEE
-- 本次新增：ORG_EMP_TENURE（任职子表）；ORG_EMPORG 为平台自带（机构树用）
-- 说明：以 UAT 实际列宽为准，执行前请先用 ALL_TAB_COLUMNS 核对，避免重复加列。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 1. 内部单位：补齐主数据需要的列
-- ---------------------------------------------------------------------------
ALTER TABLE ORG_ORGANIZATION ADD (
    UNIFIEDCODE      VARCHAR2(30),   -- 统一社会信用代码
    ORG_OWNED        VARCHAR2(32),   -- 所属公司（orgOwned）
    PID_EQUITY       VARCHAR2(32),   -- 股权上级
    PID_CONSOLIDATE  VARCHAR2(32),   -- 合并报表上级
    PID_REPORT_ORG   VARCHAR2(32),   -- 单体上级
    RECORD_UUID      VARCHAR2(64),   -- 记录级 uuid
    INVEST_PUSH_DATA_TIME TIMESTAMP  -- 最近一次推送时间
);
-- PORGCODE（上级管理组织代码）、PARENTMGMTORG、PARENTORGID、ORGSEQ、ORGLEVEL 平台已有

COMMENT ON COLUMN ORG_ORGANIZATION.UNIFIEDCODE IS '统一社会信用代码';
COMMENT ON COLUMN ORG_ORGANIZATION.ORG_OWNED   IS '所属公司';
COMMENT ON COLUMN ORG_ORGANIZATION.PID_EQUITY  IS '股权上级';
COMMENT ON COLUMN ORG_ORGANIZATION.PID_CONSOLIDATE IS '合并报表上级';
COMMENT ON COLUMN ORG_ORGANIZATION.PID_REPORT_ORG  IS '单体上级';
COMMENT ON COLUMN ORG_ORGANIZATION.RECORD_UUID IS '主数据记录 uuid';

-- ---------------------------------------------------------------------------
-- 2. 员工：补齐列并放宽长度
-- ---------------------------------------------------------------------------
ALTER TABLE ORG_EMPLOYEE ADD (
    LOGINNAME   VARCHAR2(50),        -- 登录名（主数据 loginName，与 USERID 同值）
    UNITCODE    VARCHAR2(32),        -- 单位代码
    UNITNAME    VARCHAR2(255),       -- 单位名称
    POSICODE    VARCHAR2(12),        -- 岗位编码
    POSINAME    VARCHAR2(255)        -- 岗位名称
);
-- USERID、ORGID、ORGNAME、OPERATORID、RECORD_UUID、TENANT_ID 平台已有

-- 主数据单位代码是 10 位，平台当年只有 8 位，必须放宽
ALTER TABLE ORG_EMPLOYEE MODIFY UNITCODE VARCHAR2(32);
-- 手机号带分机、办公电话带区号时容易超长
ALTER TABLE ORG_EMPLOYEE MODIFY MOBILENO VARCHAR2(30);
ALTER TABLE ORG_EMPLOYEE MODIFY OTEL     VARCHAR2(20);

COMMENT ON COLUMN ORG_EMPLOYEE.LOGINNAME IS '登录名（与 USERID 同值）';
COMMENT ON COLUMN ORG_EMPLOYEE.UNITCODE  IS '单位代码';
COMMENT ON COLUMN ORG_EMPLOYEE.POSICODE  IS '岗位编码';

-- ---------------------------------------------------------------------------
-- 3. 任职子表：一名员工多条任职（主数据 renzhi 是数组）
--    语义：按 EMPCODE 全量覆盖（推一次 = 该员工当前全部任职）
-- ---------------------------------------------------------------------------
CREATE TABLE ORG_EMP_TENURE (
    RZID           NUMBER(20)      NOT NULL,
    EMPCODE        VARCHAR2(30)    NOT NULL,
    RZCODE         VARCHAR2(30)    NOT NULL,   -- 任职代码，同一员工内唯一
    DATASTATUS     VARCHAR2(6),                -- E / F
    EMPLOYMENTTYPE VARCHAR2(40),               -- 1 主任职 2 兼职 3 挂职 4 委派 5 借调
    ORGCODE        VARCHAR2(32),               -- 任职单位代码
    ORGNAME        VARCHAR2(500),              -- 任职单位名称
    DEPTCODE       VARCHAR2(32),               -- 任职部门代码
    POSICODE       VARCHAR2(12),
    POSINAME       VARCHAR2(255),
    STARTDATE      DATE,
    ENDDATE        DATE,
    REF_ID         VARCHAR2(64),               -- 记录 uuid
    TENANT_ID      VARCHAR2(64)    DEFAULT 'default' NOT NULL,
    CREATETIME     TIMESTAMP       DEFAULT SYSDATE,
    LASTUPDATE     TIMESTAMP       DEFAULT SYSDATE,
    CONSTRAINT PK_ORG_EMP_TENURE PRIMARY KEY (RZID)
);

CREATE INDEX IDX_EMP_TENURE_EMP ON ORG_EMP_TENURE (EMPCODE);

COMMENT ON TABLE  ORG_EMP_TENURE IS '员工任职（主数据 renzhi 落点）';
COMMENT ON COLUMN ORG_EMP_TENURE.RZCODE IS '任职代码，同一员工内唯一';
COMMENT ON COLUMN ORG_EMP_TENURE.EMPLOYMENTTYPE IS '任职类型：1主任职 2兼职 3挂职 4委派 5借调';

-- ---------------------------------------------------------------------------
-- 4. 序列（接口用序列生成主键，不用自增列）
-- ---------------------------------------------------------------------------
CREATE SEQUENCE SEQ_ORG_ORGANIZATION START WITH 100001 INCREMENT BY 1;
CREATE SEQUENCE SEQ_ORG_EMPLOYEE     START WITH 100001 INCREMENT BY 1;
CREATE SEQUENCE SEQ_ORG_EMP_TENURE   START WITH 100001 INCREMENT BY 1;

-- ---------------------------------------------------------------------------
-- 5. 校验（部署后自查）
-- ---------------------------------------------------------------------------
-- SELECT COLUMN_NAME, DATA_TYPE, DATA_LENGTH
--   FROM ALL_TAB_COLUMNS
--  WHERE TABLE_NAME IN ('ORG_ORGANIZATION','ORG_EMPLOYEE','ORG_EMP_TENURE')
--  ORDER BY TABLE_NAME, COLUMN_ID;
--
-- SELECT SEQUENCE_NAME, LAST_NUMBER FROM ALL_SEQUENCES
--  WHERE SEQUENCE_NAME LIKE 'SEQ_ORG%';
