package com.example.yqt.masterdata;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.alibaba.fastjson.JSON;
import com.example.yqt.masterdata.model.EmpOrgRecord;
import com.example.yqt.masterdata.model.EmployeeRecord;
import com.example.yqt.masterdata.model.OrgRecord;
import com.example.yqt.masterdata.model.TenureRecord;
import com.example.yqt.masterdata.store.MasterDataStore;

/**
 * 调试用查询接口：直接看内存里的四张"表"，用来核对落库结果。
 *
 * <p>生产环境这些数据在达梦库里，用 SQL 查即可；Demo 里用这几个接口替代。</p>
 */
@RestController
@RequestMapping("/api/masterdata")
public class MasterDataDebugController {

    private final MasterDataStore store;

    public MasterDataDebugController(MasterDataStore store) {
        this.store = store;
    }

    @GetMapping("/orgs")
    public String orgs() {
        List<OrgRecord> list = new ArrayList<OrgRecord>(store.allOrgs());
        list.sort((a, b) -> Long.compare(a.orgId, b.orgId));
        return JSON.toJSONString(list);
    }

    @GetMapping("/employees")
    public String employees() {
        List<EmployeeRecord> list = new ArrayList<EmployeeRecord>(store.allEmps());
        list.sort((a, b) -> Long.compare(a.empId, b.empId));
        return JSON.toJSONString(list);
    }

    @GetMapping("/tenures")
    public String tenures() {
        Map<String, List<TenureRecord>> map = store.allTenures();
        Map<String, List<TenureRecord>> sorted = new LinkedHashMap<String, List<TenureRecord>>();
        for (String k : new java.util.TreeSet<String>(map.keySet())) {
            sorted.put(k, map.get(k));
        }
        return JSON.toJSONString(sorted);
    }

    @GetMapping("/emporg")
    public String empOrg() {
        List<EmpOrgRecord> list = new ArrayList<EmpOrgRecord>(store.allEmpOrgs());
        return JSON.toJSONString(list);
    }

    @PostMapping("/reset")
    public String reset() {
        store.clear();
        return "{\"code\":200,\"msg\":\"已清空\"}";
    }
}
