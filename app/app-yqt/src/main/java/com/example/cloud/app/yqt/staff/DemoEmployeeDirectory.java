package com.example.cloud.app.yqt.staff;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 员工目录的数据库实现（MySQL8 表 {@code yqt_employee_dir}）。
 *
 * <p>刻意保留两条现场踩过的口径：</p>
 * <ul>
 *   <li>本地 USERID 是登录名（hequn），EMPCODE 当前也等于登录名，</li>
 *   <li>一轻通 staff/list 的 code 是工号（106696），两边对不上，
 *       当前唯一能对上的是姓名（EMPNAME）。</li>
 * </ul>
 * <p>所以代码里按 empcode -&gt; empname -&gt; email 的顺序降级查询。</p>
 *
 * <h3>微服务改造点</h3>
 * <p>原实现把 5 个演示账号 hardcode 在构造函数里的 LinkedHashMap 中。
 * 现在改为读 MySQL 表，账号目录可以由主数据服务同步进来，
 * 也避免"改个账号要重新打包"。表结构与初始 5 条种子数据见
 * {@code src/main/resources/db/schema-mysql.sql}。</p>
 */
@Component
public class DemoEmployeeDirectory implements EmployeeDirectory {

    private static final Logger log = LoggerFactory.getLogger(DemoEmployeeDirectory.class);

    private final JdbcTemplate jdbc;

    public DemoEmployeeDirectory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String findField(String account, String field) {
        if (account == null || account.trim().length() == 0) {
            return null;
        }
        String col = columnOf(field);
        if (col == null) {
            return null;
        }
        try {
            List<String> list = jdbc.queryForList(
                    "SELECT " + col + " FROM yqt_employee_dir WHERE ACCOUNT = ?",
                    String.class, account.trim());
            return list.isEmpty() ? null : list.get(0);
        } catch (RuntimeException e) {
            log.warn("[YQT] 查询员工目录失败，账号={}，字段={}，原因={}", account, field, e.getMessage());
            return null;
        }
    }

    /** 演示页展示用：按 SORT_NO 顺序返回全部账号 */
    public Map<String, Map<String, String>> snapshot() {
        final Map<String, Map<String, String>> all = new LinkedHashMap<String, Map<String, String>>();
        try {
            jdbc.query("SELECT ACCOUNT, EMPCODE, EMPNAME, EMAIL FROM yqt_employee_dir ORDER BY SORT_NO, ACCOUNT",
                    rs -> {
                        Map<String, String> row = new LinkedHashMap<String, String>();
                        row.put("empcode", rs.getString("EMPCODE"));
                        row.put("empname", rs.getString("EMPNAME"));
                        row.put("email", rs.getString("EMAIL"));
                        all.put(rs.getString("ACCOUNT"), row);
                    });
        } catch (RuntimeException e) {
            log.warn("[YQT] 读取员工目录快照失败：{}", e.getMessage());
        }
        return all;
    }

    /**
     * 字段名 → 列名。
     *
     * <p>白名单映射，不把外部传入的字段名直接拼进 SQL。</p>
     */
    private static String columnOf(String field) {
        if (field == null) {
            return null;
        }
        String f = field.trim().toLowerCase();
        if ("empcode".equals(f)) {
            return "EMPCODE";
        }
        if ("empname".equals(f)) {
            return "EMPNAME";
        }
        if ("email".equals(f)) {
            return "EMAIL";
        }
        return null;
    }
}
