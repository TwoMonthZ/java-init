-- =====================================================================
-- 一轻通服务(integrated-yqt-service) 独立库 integrated_yqt
-- 原单体里这些状态都在内存（ConcurrentHashMap / AtomicLong），
-- 拆成微服务后必须落库，否则多实例之间状态互相看不见。
-- 全部用 CREATE TABLE IF NOT EXISTS，可重复执行。
-- =====================================================================

-- ---------------------------------------------------------------------
-- 员工目录：账号(登录名) → 工号/姓名
-- 原实现 DemoEmployeeDirectory 里硬编码了 5 个演示账号。
-- 口径（现场踩过）：本地 USERID 是登录名(hequn)，EMPCODE 当前也等于登录名；
-- 一轻通 staff/list 的 code 是工号(106696)，两边对不上，
-- 唯一能对上的是姓名 EMPNAME，所以映射按 empcode → empname → email 降级。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS yqt_employee_dir (
    ACCOUNT     VARCHAR(64)  NOT NULL COMMENT '本地登录名，原 USERID',
    EMPCODE     VARCHAR(64)           DEFAULT NULL COMMENT '工号',
    EMPNAME     VARCHAR(128)          DEFAULT NULL COMMENT '姓名',
    EMAIL       VARCHAR(128)          DEFAULT NULL COMMENT '邮箱',
    TENANT_ID   VARCHAR(64)  NOT NULL DEFAULT 'default' COMMENT '租户',
    SORT_NO     INT          NOT NULL DEFAULT 0 COMMENT '演示页展示顺序',
    CREATETIME  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    LASTUPDATE  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (ACCOUNT)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci
  COMMENT = '一轻通员工目录（账号映射用）';

-- ---------------------------------------------------------------------
-- BPS 待阅(通知)实例状态。原 DemoBpsGateway.notificationStates
-- 状态取值：UNREAD 未阅 / READ 已阅 / DELETED 已撤回
-- 演示用的自增起点是 1024（与原 AtomicLong(1024L) 一致），
-- 因此 AUTO_INCREMENT 也从 1025 开始。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS yqt_notification (
    NOTIFICATION_ID BIGINT       NOT NULL AUTO_INCREMENT COMMENT '通知实例ID',
    STATE           VARCHAR(16)  NOT NULL DEFAULT 'UNREAD' COMMENT 'UNREAD/READ/DELETED',
    TENANT_ID       VARCHAR(64)  NOT NULL DEFAULT 'default' COMMENT '租户',
    CREATETIME      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    LASTUPDATE      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (NOTIFICATION_ID)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci AUTO_INCREMENT = 1025
  COMMENT = 'BPS 待阅实例状态';

-- ---------------------------------------------------------------------
-- 流程实例状态。原 DemoBpsGateway.processStates
-- 取值沿用 BPS：7 已完成 / 8 已终止 / 其它未结束（未登记时返回 2）
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS yqt_process_state (
    PROCESS_INST_ID VARCHAR(64) NOT NULL COMMENT '流程实例ID',
    STATE           INT         NOT NULL COMMENT 'BPS 状态码',
    TENANT_ID       VARCHAR(64) NOT NULL DEFAULT 'default' COMMENT '租户',
    CREATETIME      DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    LASTUPDATE      DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (PROCESS_INST_ID)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci
  COMMENT = 'BPS 流程实例状态';

-- ---------------------------------------------------------------------
-- 演示账号种子数据（与原 DemoEmployeeDirectory 的 5 条完全一致）
-- ---------------------------------------------------------------------
INSERT INTO yqt_employee_dir (ACCOUNT, EMPCODE, EMPNAME, EMAIL, SORT_NO)
VALUES ('hequn', 'hequn', '何群', 'hequn@bjyq.com.cn', 1),
       ('lisi', 'lisi', '李四', 'lisi@bjyq.com.cn', 2),
       ('zhangsan', 'zhangsan', '张三', 'zhangsan@bjyq.com.cn', 3),
       ('wangwu', 'wangwu', '王五', 'wangwu@bjyq.com.cn', 4),
       ('zhaoliu', 'zhaoliu', '赵六', 'zhaoliu@bjyq.com.cn', 5)
ON DUPLICATE KEY UPDATE EMPCODE = VALUES(EMPCODE),
                        EMPNAME = VALUES(EMPNAME),
                        EMAIL   = VALUES(EMAIL),
                        SORT_NO = VALUES(SORT_NO);
