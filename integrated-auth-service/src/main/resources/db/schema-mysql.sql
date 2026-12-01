-- ============================================================================
--  integrated-auth-service 数据库结构（MySQL 8.0）
--  库：integrated_cloud
--
--  设计要点
--  1. 本脚本由 spring.sql.init 在每次启动时执行，必须幂等。
--     - 表结构：CREATE TABLE IF NOT EXISTS
--     - 权限/角色/角色权限（配置类数据）：ON DUPLICATE KEY UPDATE，
--       改了代码里的种子就跟着变，符合"配置即代码"。
--     - 用户（运行态数据）：INSERT IGNORE。
--       用户改过密码、被停用过，重启服务绝不能把这些状态冲掉——这是本脚本
--       和配置类数据唯一的区别，也是最容易被写错的一处。
--  2. 主键策略：种子数据用固定小 ID（1..N），业务新增从 1000 起，
--     这样"人肉写的种子"和"程序生成的主键"永不相撞。
--  3. 组织树用 ORG_PATH（形如 .1.5.6.）+ ORG_LEVEL 冗余存储，
--     数据权限"本单位及下级"一条 LIKE '.1.5.%' 就能算出来，
--     不用递归查库（MySQL 8 虽然有 CTE，但每次列表查询都递归代价太高）。
--  4. 密码列 100 字符：BCrypt 输出恒为 60 字符，留余量给将来换
--     更长的算法（如 argon2 编码后约 100 字符）而不必改表。
-- ============================================================================

-- ---------------------------------------------------------------- 单位（组织树）
CREATE TABLE IF NOT EXISTS `auth_org` (
    `ORG_ID`         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '单位ID',
    `ORG_CODE`       VARCHAR(64)  NOT NULL COMMENT '单位编码，业务唯一键',
    `ORG_NAME`       VARCHAR(200) NOT NULL COMMENT '单位名称',
    `PARENT_ID`      BIGINT       DEFAULT NULL COMMENT '上级单位ID，顶级为 NULL',
    `ORG_PATH`       VARCHAR(500) NOT NULL DEFAULT '.' COMMENT '层级路径，形如 .1.5.6.，用于子树查询',
    `ORG_LEVEL`      INT          NOT NULL DEFAULT 1 COMMENT '层级，顶级为 1',
    `ORG_TYPE`       VARCHAR(32)  NOT NULL DEFAULT 'department' COMMENT 'company=公司 department=部门 group=小组',
    `LEADER_USER_ID` BIGINT       DEFAULT NULL COMMENT '负责人用户ID',
    `SORT_NO`        INT          NOT NULL DEFAULT 0 COMMENT '同级排序号',
    `STATUS`         VARCHAR(8)   NOT NULL DEFAULT '01' COMMENT '01=正常 02=停用',
    `REMARK`         VARCHAR(500) DEFAULT NULL COMMENT '备注',
    `TENANT_ID`      VARCHAR(64)  NOT NULL DEFAULT 'default' COMMENT '租户',
    `CREATETIME`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `LASTUPDATE`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (`ORG_ID`),
    UNIQUE KEY `UK_AUTH_ORG_CODE` (`ORG_CODE`),
    KEY `IDX_AUTH_ORG_PARENT` (`PARENT_ID`),
    KEY `IDX_AUTH_ORG_PATH` (`ORG_PATH`(100))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '单位（组织树）';

-- ---------------------------------------------------------------- 用户
CREATE TABLE IF NOT EXISTS `auth_user` (
    `USER_ID`              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '用户ID',
    `USERNAME`             VARCHAR(64)  NOT NULL COMMENT '登录名',
    `PASSWORD`             VARCHAR(100) NOT NULL COMMENT 'BCrypt 密文（60 字符）',
    `REAL_NAME`            VARCHAR(64)  DEFAULT NULL COMMENT '姓名',
    `ORG_ID`               BIGINT       DEFAULT NULL COMMENT '所属单位ID',
    `EMAIL`                VARCHAR(128) DEFAULT NULL COMMENT '邮箱',
    `MOBILE`               VARCHAR(32)  DEFAULT NULL COMMENT '手机号',
    `STATUS`               VARCHAR(8)   NOT NULL DEFAULT '01' COMMENT '01=正常 02=停用',
    `LOGIN_FAIL_COUNT`     INT          NOT NULL DEFAULT 0 COMMENT '连续登录失败次数',
    `LOCK_UNTIL`           DATETIME     DEFAULT NULL COMMENT '锁定截止时间，NULL 表示未锁定',
    `LAST_LOGIN_TIME`      DATETIME     DEFAULT NULL COMMENT '最后登录时间',
    `LAST_LOGIN_IP`        VARCHAR(64)  DEFAULT NULL COMMENT '最后登录IP',
    `PASSWORD_UPDATE_TIME` DATETIME     DEFAULT NULL COMMENT '密码最后修改时间',
    `TENANT_ID`            VARCHAR(64)  NOT NULL DEFAULT 'default' COMMENT '租户',
    `CREATETIME`           DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `LASTUPDATE`           DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (`USER_ID`),
    UNIQUE KEY `UK_AUTH_USER_USERNAME` (`USERNAME`),
    KEY `IDX_AUTH_USER_ORG` (`ORG_ID`),
    KEY `IDX_AUTH_USER_STATUS` (`STATUS`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '用户';

-- ---------------------------------------------------------------- 角色
CREATE TABLE IF NOT EXISTS `auth_role` (
    `ROLE_ID`    BIGINT       NOT NULL AUTO_INCREMENT COMMENT '角色ID',
    `ROLE_CODE`  VARCHAR(64)  NOT NULL COMMENT '角色编码，业务唯一键',
    `ROLE_NAME`  VARCHAR(100) NOT NULL COMMENT '角色名称',
    `DATA_SCOPE` VARCHAR(16)  NOT NULL DEFAULT 'SELF' COMMENT '数据范围 ALL/ORG_TREE/ORG/SELF',
    `STATUS`     VARCHAR(8)   NOT NULL DEFAULT '01' COMMENT '01=正常 02=停用',
    `SORT_NO`    INT          NOT NULL DEFAULT 0 COMMENT '排序号',
    `REMARK`     VARCHAR(500) DEFAULT NULL COMMENT '备注',
    `CREATETIME` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `LASTUPDATE` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (`ROLE_ID`),
    UNIQUE KEY `UK_AUTH_ROLE_CODE` (`ROLE_CODE`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '角色';

-- ---------------------------------------------------------------- 权限
CREATE TABLE IF NOT EXISTS `auth_perm` (
    `PERM_ID`     BIGINT       NOT NULL AUTO_INCREMENT COMMENT '权限ID',
    `PERM_CODE`   VARCHAR(100) NOT NULL COMMENT '权限编码，如 user:list',
    `PERM_NAME`   VARCHAR(100) NOT NULL COMMENT '权限名称',
    `PERM_TYPE`   VARCHAR(16)  NOT NULL DEFAULT 'BUTTON' COMMENT 'MENU=菜单 BUTTON=按钮 API=接口',
    `PARENT_ID`   BIGINT       NOT NULL DEFAULT 0 COMMENT '上级权限ID，0 表示顶层',
    `PATH`        VARCHAR(200) DEFAULT NULL COMMENT '前端路由或后端接口路径',
    `HTTP_METHOD` VARCHAR(16)  DEFAULT NULL COMMENT 'API 类型权限对应的请求方法',
    `SORT_NO`     INT          NOT NULL DEFAULT 0 COMMENT '排序号',
    `CREATETIME`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (`PERM_ID`),
    UNIQUE KEY `UK_AUTH_PERM_CODE` (`PERM_CODE`),
    KEY `IDX_AUTH_PERM_PARENT` (`PARENT_ID`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '权限';

-- ---------------------------------------------------------------- 用户-角色
CREATE TABLE IF NOT EXISTS `auth_user_role` (
    `USER_ID` BIGINT NOT NULL COMMENT '用户ID',
    `ROLE_ID` BIGINT NOT NULL COMMENT '角色ID',
    PRIMARY KEY (`USER_ID`, `ROLE_ID`),
    KEY `IDX_AUTH_UR_ROLE` (`ROLE_ID`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '用户角色关联';

-- ---------------------------------------------------------------- 角色-权限
CREATE TABLE IF NOT EXISTS `auth_role_perm` (
    `ROLE_ID` BIGINT NOT NULL COMMENT '角色ID',
    `PERM_ID` BIGINT NOT NULL COMMENT '权限ID',
    PRIMARY KEY (`ROLE_ID`, `PERM_ID`),
    KEY `IDX_AUTH_RP_PERM` (`PERM_ID`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '角色权限关联';


-- ============================================================================
--  种子数据
--  密码约定（BCrypt，与 README 第 8 章一致）：
--    admin    / Admin@2026     超级管理员，数据范围 ALL
--    hequn    / Invest@2026    投资管理部管理员，数据范围 ORG_TREE
--    zhangsan / Tech@2026      数字科技公司管理员，数据范围 ORG_TREE
--    zhaoliu  / User@2026      财务中心普通用户，数据范围 SELF
--    lisi     / Finance@2026   财务中心普通用户，数据范围 SELF
--    wangwu   / Audit@2026     审计员，数据范围 ALL（只读全量）
-- ============================================================================

-- ---------------------------------------------------------------- 单位
INSERT INTO `auth_org` (`ORG_ID`, `ORG_CODE`, `ORG_NAME`, `PARENT_ID`, `ORG_PATH`, `ORG_LEVEL`, `ORG_TYPE`, `SORT_NO`, `STATUS`, `REMARK`)
VALUES (1, 'ORG_ROOT',     '一轻控股集团有限公司', NULL, '.1.',     1, 'company',    1, '01', '集团总部'),
       (2, 'ORG_INVEST',   '投资管理部',         1,    '.1.2.',   2, 'department', 1, '01', '负责股权投资业务'),
       (3, 'ORG_RESEARCH', '研发中心',           1,    '.1.3.',   2, 'department', 2, '01', '技术研发'),
       (4, 'ORG_FINANCE',  '财务中心',           1,    '.1.4.',   2, 'department', 3, '01', '财务管理'),
       (5, 'ORG_TECH',     '数字科技公司',       1,    '.1.5.',   2, 'company',    4, '01', '全资子公司'),
       (6, 'ORG_TECH_DEV', '研发一组',           5,    '.1.5.6.', 3, 'group',      1, '01', '数字科技公司下属小组')
ON DUPLICATE KEY UPDATE `ORG_NAME` = VALUES(`ORG_NAME`),
                        `PARENT_ID` = VALUES(`PARENT_ID`),
                        `ORG_PATH` = VALUES(`ORG_PATH`),
                        `ORG_LEVEL` = VALUES(`ORG_LEVEL`),
                        `ORG_TYPE` = VALUES(`ORG_TYPE`),
                        `SORT_NO` = VALUES(`SORT_NO`),
                        `REMARK` = VALUES(`REMARK`);

-- ---------------------------------------------------------------- 用户（INSERT IGNORE：绝不复位已有账号状态）
INSERT IGNORE INTO `auth_user` (`USER_ID`, `USERNAME`, `PASSWORD`, `REAL_NAME`, `ORG_ID`, `EMAIL`, `MOBILE`, `STATUS`, `PASSWORD_UPDATE_TIME`)
VALUES (1, 'admin',    '$2a$10$bbemZy0LHztpwtbnJRLdtuS//Iohc/12tLk18dbki2zb4Rsf3UfW6', '系统管理员', 1, 'admin@bjyq.com.cn',    '13800000001', '01', NOW()),
       (2, 'hequn',    '$2a$10$5hDbQ8l8fzTnNSnp1G4TxeyCrd3YV62SfVIsB6pYj/cRH.VUv5QG6', '何群',       2, 'hequn@bjyq.com.cn',    '13800000002', '01', NOW()),
       (3, 'zhangsan', '$2a$10$2bKuZ0Y31VvB0QgJtgLWHuO3czuVEWeSt/OQ5Tl2A3XBYdoCwGgOe', '张三',       5, 'zhangsan@bjyq.com.cn', '13800000003', '01', NOW()),
       (4, 'zhaoliu',  '$2a$10$JH1Yl.2Wo8KkD4Jnto3lLOO2Lc5dDaqjOJQZnMMQPDJBJNSWRSCuS', '赵六',       4, 'zhaoliu@bjyq.com.cn',  '13800000004', '01', NOW()),
       (5, 'lisi',     '$2a$10$gHDeh1gZDOwK3scvi0XL1OMWoIawX.U5mrqwOjaYUP1NvTBaGyrW.', '李四',       4, 'lisi@bjyq.com.cn',     '13800000005', '01', NOW()),
       (6, 'wangwu',   '$2a$10$a5pNZa5gbIsUAOrD4AxBz.RBCijxJ1omBojIJpfFtfhK6.60BKe8q', '王五',       4, 'wangwu@bjyq.com.cn',   '13800000006', '01', NOW());

-- ---------------------------------------------------------------- 角色
INSERT INTO `auth_role` (`ROLE_ID`, `ROLE_CODE`, `ROLE_NAME`, `DATA_SCOPE`, `STATUS`, `SORT_NO`, `REMARK`)
VALUES (1, 'SUPER_ADMIN', '超级管理员', 'ALL',      '01', 1, '拥有全部权限与全部数据'),
       (2, 'ORG_ADMIN',   '单位管理员', 'ORG_TREE', '01', 2, '管理本单位及下级单位的用户'),
       (3, 'AUDITOR',     '审计员',     'ALL',      '01', 3, '只读全部数据，用于审计'),
       (4, 'USER',        '普通用户',   'SELF',     '01', 4, '只能看到自己的信息')
ON DUPLICATE KEY UPDATE `ROLE_NAME` = VALUES(`ROLE_NAME`),
                        `DATA_SCOPE` = VALUES(`DATA_SCOPE`),
                        `SORT_NO` = VALUES(`SORT_NO`),
                        `REMARK` = VALUES(`REMARK`);

-- ---------------------------------------------------------------- 权限
INSERT INTO `auth_perm` (`PERM_ID`, `PERM_CODE`, `PERM_NAME`, `PERM_TYPE`, `PARENT_ID`, `PATH`, `HTTP_METHOD`, `SORT_NO`)
VALUES (1,  'dashboard:menu',  '概览菜单',     'MENU',   0, '/rbac.html#/dashboard', NULL, 1),
       (2,  'dashboard:view',  '查看概览',     'BUTTON', 1, NULL, NULL, 2),

       (10, 'user:menu',       '用户管理菜单', 'MENU',   0, '/rbac.html#/users', NULL, 10),
       (11, 'user:list',       '查看用户',     'BUTTON', 10, '/auth/users', 'GET', 11),
       (12, 'user:add',        '新增用户',     'BUTTON', 10, '/auth/users', 'POST', 12),
       (13, 'user:edit',       '编辑用户',     'BUTTON', 10, '/auth/users/{id}', 'PUT', 13),
       (14, 'user:delete',     '删除用户',     'BUTTON', 10, '/auth/users/{id}', 'DELETE', 14),
       (15, 'user:resetPwd',   '重置密码',     'BUTTON', 10, '/auth/users/{id}/password', 'POST', 15),
       (16, 'user:status',     '启用停用用户', 'BUTTON', 10, '/auth/users/{id}/status', 'POST', 16),
       (17, 'user:assignRole', '分配角色',     'BUTTON', 10, '/auth/users/{id}/roles', 'PUT', 17),

       (20, 'org:menu',        '单位管理菜单', 'MENU',   0, '/rbac.html#/orgs', NULL, 20),
       (21, 'org:list',        '查看单位',     'BUTTON', 20, '/auth/orgs', 'GET', 21),
       (22, 'org:add',         '新增单位',     'BUTTON', 20, '/auth/orgs', 'POST', 22),
       (23, 'org:edit',        '编辑单位',     'BUTTON', 20, '/auth/orgs/{id}', 'PUT', 23),
       (24, 'org:delete',      '删除单位',     'BUTTON', 20, '/auth/orgs/{id}', 'DELETE', 24),

       (30, 'role:menu',       '角色管理菜单', 'MENU',   0, '/rbac.html#/roles', NULL, 30),
       (31, 'role:list',       '查看角色',     'BUTTON', 30, '/auth/roles', 'GET', 31),
       (32, 'role:add',        '新增角色',     'BUTTON', 30, '/auth/roles', 'POST', 32),
       (33, 'role:edit',       '编辑角色',     'BUTTON', 30, '/auth/roles/{id}', 'PUT', 33),
       (34, 'role:delete',     '删除角色',     'BUTTON', 30, '/auth/roles/{id}', 'DELETE', 34),
       (35, 'role:assignPerm', '分配权限',     'BUTTON', 30, '/auth/roles/{id}/perms', 'PUT', 35)
ON DUPLICATE KEY UPDATE `PERM_NAME` = VALUES(`PERM_NAME`),
                        `PERM_TYPE` = VALUES(`PERM_TYPE`),
                        `PARENT_ID` = VALUES(`PARENT_ID`),
                        `PATH` = VALUES(`PATH`),
                        `HTTP_METHOD` = VALUES(`HTTP_METHOD`),
                        `SORT_NO` = VALUES(`SORT_NO`);

-- ---------------------------------------------------------------- 用户-角色
INSERT INTO `auth_user_role` (`USER_ID`, `ROLE_ID`)
VALUES (1, 1),
       (2, 2),
       (3, 2),
       (4, 4),
       (5, 4),
       (6, 3)
ON DUPLICATE KEY UPDATE `ROLE_ID` = VALUES(`ROLE_ID`);

-- ---------------------------------------------------------------- 角色-权限
-- 超级管理员：全部权限（用 SELECT 自动跟随权限表，新增权限不用改脚本）
INSERT IGNORE INTO `auth_role_perm` (`ROLE_ID`, `PERM_ID`)
SELECT 1, `PERM_ID` FROM `auth_perm`;

-- 单位管理员：用户增改查 + 单位查看 + 概览
INSERT IGNORE INTO `auth_role_perm` (`ROLE_ID`, `PERM_ID`)
VALUES (2, 1), (2, 2), (2, 10), (2, 11), (2, 12), (2, 13), (2, 15), (2, 16), (2, 17), (2, 20), (2, 21);

-- 审计员：全部只读
INSERT IGNORE INTO `auth_role_perm` (`ROLE_ID`, `PERM_ID`)
VALUES (3, 1), (3, 2), (3, 10), (3, 11), (3, 20), (3, 21), (3, 30), (3, 31);

-- 普通用户：只有概览
INSERT IGNORE INTO `auth_role_perm` (`ROLE_ID`, `PERM_ID`)
VALUES (4, 1), (4, 2);

-- ---------------------------------------------------------------- 主键起点
-- 种子用 1..N，业务新增从 1000 起。已经超过 1000 时 MySQL 会忽略这次设定（不会回退）。
ALTER TABLE `auth_org`  AUTO_INCREMENT = 1000;
ALTER TABLE `auth_user` AUTO_INCREMENT = 1000;
ALTER TABLE `auth_role` AUTO_INCREMENT = 1000;
ALTER TABLE `auth_perm` AUTO_INCREMENT = 1000;
