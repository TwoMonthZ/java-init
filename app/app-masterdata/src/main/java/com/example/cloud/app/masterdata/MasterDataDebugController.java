package com.example.cloud.app.masterdata;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.alibaba.fastjson.JSON;
import com.example.cloud.app.masterdata.model.EmpOrgRecord;
import com.example.cloud.app.masterdata.model.EmployeeRecord;
import com.example.cloud.app.masterdata.model.OrgRecord;
import com.example.cloud.app.masterdata.model.TenureRecord;
import com.example.cloud.app.masterdata.store.MasterDataStore;

/**
 * 调试用查询接口：直接查 MySQL 里的四张表，用来核对落库结果。
 *
 * <p>路径与原单体一致（{@code /api/masterdata/**}），网关按前缀透传。</p>
 */
@RestController
@RequestMapping("/api/masterdata")
public class MasterDataDebugController {

    private final MasterDataStore store;
    private final MasterDataOrgService orgService;

    public MasterDataDebugController(MasterDataStore store, MasterDataOrgService orgService) {
        this.store = store;
        this.orgService = orgService;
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
        // 表清空了，缓存里的旧机构必须一起失效，否则重置后仍能查到已删除的单位
        orgService.evictOrgCache();
        return "{\"code\":200,\"msg\":\"已清空\"}";
    }
}
