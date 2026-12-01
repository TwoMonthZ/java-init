-- ============================================================================
-- 主数据服务（integrated-masterdata-service）MySQL 8.0 建表脚本
--
-- 原脚本 src/main/resources/sql/dm-schema.sql 是达梦 DM8 语法
-- （ALTER TABLE ... ADD (...)、VARCHAR2、NUMBER、CREATE SEQUENCE、SYSDATE、
--   COMMENT ON COLUMN），MySQL 一条都不认，因此整份重写。
--
-- 对应关系：
--   ORG_ORGANIZATION  机构表（原平台自带，这里补上主数据需要的列）
--   ORG_EMPLOYEE      员工表（同上）
--   ORG_EMP_TENURE    任职表（本次新建，PK = RZID）
--   ORG_EMPORG        员工-机构关系（原平台自带，机构树里展示员工靠它）
--   INTEGRATED_SEQ    号段表，替代达梦的 CREATE SEQUENCE
--
-- 号段起点与原脚本一致：SEQ_ORG_ORGANIZATION / SEQ_ORG_EMPLOYEE /
-- SEQ_ORG_EMP_TENURE 都是 START WITH 100001，所以这里 SEQ_VAL 初值 100000，
-- 第一次 nextVal 得到 100001（与原内存版 AtomicLong(100000).incrementAndGet() 相同）。
--
-- 本脚本由 spring.sql.init 在每次启动时执行，必须幂等。
-- ============================================================================

-- ---------------------------------------------------------------- 机构
CREATE TABLE IF NOT EXISTS ORG_ORGANIZATION (
    ORGID                 BIGINT       NOT NULL,
    ORGCODE               VARCHAR(64)  NOT NULL COMMENT '机构代码，主数据 code',
    ORGNAME               VARCHAR(500)          COMMENT '机构名称，主数据 orgFullName（缺省用 code 兜底）',
    ORGJC                 VARCHAR(255)          COMMENT '机构简称，主数据 orgShortName',
    ORGSEQ                VARCHAR(500)          COMMENT '平台路径码，格式 .ORGID. 或 .父ORGID.本ORGID.',
    ORGLEVEL              INT                   COMMENT '层级，按 orgPath 中 / 的个数 + 1',
    ORGTYPE               VARCHAR(32)           COMMENT 'COF_ORGTYPE：company / department / virtual_org',
    ORGZTYPE              VARCHAR(8)            COMMENT '单位性质编码：01 法人单位 / 02 部门 / 03 其他',
    ORGZDESC              VARCHAR(64)           COMMENT '单位性质描述',
    ISVIRTUALORG          VARCHAR(8)            COMMENT '是否虚拟组织：01 是 / 02 否',
    ISVIRTUALORGDESC      VARCHAR(32)           COMMENT '是否虚拟组织描述',
    STATUS                VARCHAR(8)            COMMENT '状态：01 正常 / 02 注销',
    STATUSDESC            VARCHAR(32)           COMMENT '状态描述',
    PORGCODE              VARCHAR(64)           COMMENT '上级管理组织代码（主数据 parentMgmtOrg）',
    PARENTMGMTORG         VARCHAR(64)           COMMENT '上级管理组织（原样保留）',
    PARENTORGID           BIGINT                COMMENT '按 PORGCODE 回填的父节点 ORGID',
    UNIFIEDCODE           VARCHAR(30)           COMMENT '统一社会信用代码',
    PID_EQUITY            VARCHAR(32)           COMMENT '股权口径上级',
    PID_CONSOLIDATE       VARCHAR(32)           COMMENT '合并口径上级',
    PID_REPORT_ORG        VARCHAR(32)           COMMENT '报表口径上级',
    ORG_OWNED             VARCHAR(32)           COMMENT '产权归属',
    RECORD_UUID           VARCHAR(64)           COMMENT '主数据记录 uuid',
    TENANT_ID             VARCHAR(64)  NOT NULL DEFAULT 'default',
    INVEST_PUSH_DATA_TIME DATETIME              COMMENT '主数据推送时间（外层 timestamp）',
    CREATETIME            DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    LASTUPDATE            DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (ORGID),
    UNIQUE KEY UK_ORG_ORGANIZATION_CODE (ORGCODE),
    KEY IDX_ORG_ORGANIZATION_PARENT (PARENTORGID),
    KEY IDX_ORG_ORGANIZATION_NAME (ORGNAME(100))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '组织机构';

-- ---------------------------------------------------------------- 员工
CREATE TABLE IF NOT EXISTS ORG_EMPLOYEE (
    EMPID          BIGINT       NOT NULL,
    EMPCODE        VARCHAR(64)  NOT NULL COMMENT '员工代码，主数据 code',
    EMPNAME        VARCHAR(60)           COMMENT '姓名，主数据 name',
    GENDER         VARCHAR(8)            COMMENT '性别',
    MOBILENO       VARCHAR(30)           COMMENT '手机号，主数据 mobilePhone',
    OTEL           VARCHAR(20)           COMMENT '办公电话，主数据 contactPhone',
    OEMAIL         VARCHAR(255)          COMMENT '邮箱，主数据 email',
    USERID         VARCHAR(30)           COMMENT '登录账号 = LOGINNAME（列宽 30，超长截断）',
    LOGINNAME      VARCHAR(50)           COMMENT '主数据 loginName',
    STATUSCODE     VARCHAR(8)            COMMENT '01 在职 / 02 离职 / 03 退休 / 04 返聘',
    EMPSTATUS      VARCHAR(16)           COMMENT 'on / leave / off',
    DATACODE       VARCHAR(8)            COMMENT '主数据 dataStatus 原值 E/F',
    DATASTATUS     VARCHAR(64)           COMMENT '数据状态描述',
    UNITCODE       VARCHAR(32)           COMMENT '单位代码（员工级 unitCode 优先）',
    UNITNAME       VARCHAR(255)          COMMENT '单位名称',
    ORGID          BIGINT                COMMENT '按 UNITCODE 查机构表得到的 ORGID',
    ORGNAME        VARCHAR(255)          COMMENT '机构名称',
    POSICODE       VARCHAR(12)           COMMENT '主任职岗位代码',
    POSINAME       VARCHAR(255)          COMMENT '主任职岗位名称',
    RECORD_UUID    VARCHAR(64)           COMMENT '主数据记录 uuid',
    TENANT_ID      VARCHAR(64)  NOT NULL DEFAULT 'default',
    LASTUPDATE     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    CREATETIME     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (EMPID),
    UNIQUE KEY UK_ORG_EMPLOYEE_CODE (EMPCODE),
    KEY IDX_ORG_EMPLOYEE_ORG (ORGID),
    KEY IDX_ORG_EMPLOYEE_LOGINNAME (LOGINNAME)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '员工';

-- ---------------------------------------------------------------- 任职
CREATE TABLE IF NOT EXISTS ORG_EMP_TENURE (
    RZID           BIGINT       NOT NULL,
    EMPCODE        VARCHAR(30)  NOT NULL COMMENT '员工代码',
    RZCODE         VARCHAR(30)  NOT NULL COMMENT '任职代码，同一员工内唯一',
    DATASTATUS     VARCHAR(6)            COMMENT 'E / F 原样保留',
    EMPLOYMENTTYPE VARCHAR(40)           COMMENT '1 主任职 / 2 兼职 / 3 挂职 / 4 委派 / 5 借调',
    ORGCODE        VARCHAR(32)           COMMENT '任职单位代码（renzhi[].orgFullName）',
    ORGNAME        VARCHAR(500)          COMMENT '任职单位名称（查机构表得到）',
    DEPTCODE       VARCHAR(32)           COMMENT '任职部门代码（renzhi[].department）',
    POSICODE       VARCHAR(12)           COMMENT '岗位代码',
    POSINAME       VARCHAR(255)          COMMENT '岗位名称',
    STARTDATE      DATE                  COMMENT '任职开始日期',
    ENDDATE        DATE                  COMMENT '任职结束日期',
    REF_ID         VARCHAR(64)           COMMENT '主数据记录 uuid',
    TENANT_ID      VARCHAR(64)  NOT NULL DEFAULT 'default',
    CREATETIME     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    LASTUPDATE     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (RZID),
    KEY IDX_EMP_TENURE_EMP (EMPCODE)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '员工任职（按 empCode 全量覆盖）';

-- ---------------------------------------------------------------- 员工-机构关系
-- 平台机构树的员工节点来自 select_orgemp，关联的是本表而不是 ORG_EMPLOYEE.ORGID；
-- 只写员工表的 ORGID 会出现"员工列表能看到、机构树里查不到"。
CREATE TABLE IF NOT EXISTS ORG_EMPORG (
    EMPID     BIGINT      NOT NULL COMMENT '员工 ID',
    ORGID     BIGINT      NOT NULL COMMENT '机构 ID',
    ISMAIN    VARCHAR(4)           COMMENT 'y 主机构',
    TENANT_ID VARCHAR(64) NOT NULL DEFAULT 'default',
    PRIMARY KEY (EMPID),
    KEY IDX_ORG_EMPORG_ORG (ORGID)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '员工机构关系';

-- ---------------------------------------------------------------- 号段表（替代达梦 SEQUENCE）
CREATE TABLE IF NOT EXISTS INTEGRATED_SEQ (
    SEQ_NAME VARCHAR(32) NOT NULL,
    SEQ_VAL  BIGINT      NOT NULL,
    PRIMARY KEY (SEQ_NAME)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '号段表';

-- 初值 100000：第一次取值 100001，与原 DM8 脚本 START WITH 100001 一致
INSERT INTO INTEGRATED_SEQ (SEQ_NAME, SEQ_VAL) VALUES ('ORG', 100000)
    ON DUPLICATE KEY UPDATE SEQ_VAL = SEQ_VAL;
INSERT INTO INTEGRATED_SEQ (SEQ_NAME, SEQ_VAL) VALUES ('EMP', 100000)
    ON DUPLICATE KEY UPDATE SEQ_VAL = SEQ_VAL;
INSERT INTO INTEGRATED_SEQ (SEQ_NAME, SEQ_VAL) VALUES ('RZ', 100000)
    ON DUPLICATE KEY UPDATE SEQ_VAL = SEQ_VAL;
