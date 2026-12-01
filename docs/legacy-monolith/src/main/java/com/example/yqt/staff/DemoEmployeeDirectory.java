package com.example.yqt.staff;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * 员工目录的内存实现，数据取自演示页上用到的几个账号。
 *
 * <p>刻意保留两条现场踩过的口径：</p>
 * <ul>
 *   <li>本地 USERID 是登录名（hequn），EMPCODE 当前也等于登录名，</li>
 *   <li>一轻通 staff/list 的 code 是工号（106696），两边对不上，
 *       当前唯一能对上的是姓名（EMPNAME）。</li>
 * </ul>
 * <p>所以代码里按 empcode -> empname -> email 的顺序降级查询。</p>
 */
@Component
public class DemoEmployeeDirectory implements EmployeeDirectory {

    /** account -> {empcode, empname} */
    private final Map<String, Map<String, String>> employees = new LinkedHashMap<String, Map<String, String>>();

    public DemoEmployeeDirectory() {
        put("hequn", "hequn", "何群");
        put("lisi", "lisi", "李四");
        put("zhangsan", "zhangsan", "张三");
        put("wangwu", "wangwu", "王五");
        put("zhaoliu", "zhaoliu", "赵六");
    }

    private void put(String account, String empcode, String empname) {
        Map<String, String> row = new LinkedHashMap<String, String>();
        row.put("empcode", empcode);
        row.put("empname", empname);
        employees.put(account, row);
    }

    @Override
    public String findField(String account, String field) {
        if (account == null) {
            return null;
        }
        Map<String, String> row = employees.get(account.trim());
        if (row == null) {
            return null;
        }
        return row.get(field);
    }

    /** 演示页展示用 */
    public Map<String, Map<String, String>> snapshot() {
        return new LinkedHashMap<String, Map<String, String>>(employees);
    }
}
