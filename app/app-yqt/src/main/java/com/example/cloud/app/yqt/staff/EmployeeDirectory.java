package com.example.cloud.app.yqt.staff;

/**
 * 本地员工目录。
 *
 * <p>原代码用 {@code DataObjectUtil + DatabaseUtil} 查 EOS 的
 * {@code org.gocom.components.coframe.org.dataset.OrgEmployee}：
 * 本地账号（USERID）能查出 EMPCODE / EMPNAME，再拿这两个字段去一轻通
 * staff/list 换 userId。抽成接口后，演示环境用内存表，接真库时换实现即可。</p>
 */
public interface EmployeeDirectory {

    /**
     * 按登录账号取员工字段。
     *
     * @param account 本地登录账号（ORG_EMPLOYEE.USERID）
     * @param field   empcode / empname
     * @return 字段值；查不到返回 null
     */
    String findField(String account, String field);
}
