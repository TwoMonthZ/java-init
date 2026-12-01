package com.example.cloud.lab.auth.service;

import com.example.cloud.lab.auth.config.AuthProperties;
import com.example.cloud.lab.auth.model.OrgNode;
import com.example.cloud.lab.auth.store.AuthStore;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 单位树的"扁平 / 树形"互不污染回归测试。
 *
 * <p><b>为什么需要这个测试</b>：{@code OrgService.tree()} 的返回值来自两级缓存，
 * L1（Caffeine）返回的是**同一批对象实例**。早期 {@code nestedTree()} 直接在这些
 * 缓存对象上挂 {@code children}，于是"调一次 {@code /auth/orgs/tree}"就把缓存里
 * 的扁平列表永久变成了树——后续 {@code /auth/orgs} 返回嵌套结构，
 * 前端下拉框会拿到带 children 的节点，而且要等缓存过期（3600 秒）才恢复。</p>
 *
 * <p>这种缺陷不抛异常、日志无异常、单看某一个接口的响应也完全正常，
 * 只有"先调 A 再调 B"才暴露。所以必须在编译期用测试把行为锁住，
 * 而不是等页面下拉框里出现重复条目再查。</p>
 *
 * <p>测试里把 {@code store.allOrgs()} 固定返回**同一个 List 实例**，
 * 这正是真实缓存的语义（缓存命中时每次拿到的都是同一份数据）。</p>
 */
public class OrgServiceTreeIsolationTest {

    /** 造一棵两层的树：1 是根，2、3 挂在 1 下面 */
    private static List<OrgNode> sampleOrgs() {
        List<OrgNode> list = new ArrayList<OrgNode>();
        list.add(node(1L, "ORG_ROOT", null, ".1.", 1));
        list.add(node(2L, "ORG_A", 1L, ".1.2.", 2));
        list.add(node(3L, "ORG_B", 1L, ".1.3.", 2));
        return list;
    }

    private static OrgNode node(long id, String code, Long parentId, String path, int level) {
        OrgNode n = new OrgNode();
        n.orgId = id;
        n.orgCode = code;
        n.orgName = code + "-name";
        n.parentId = parentId;
        n.orgPath = path;
        n.orgLevel = level;
        n.orgType = "department";
        n.sortNo = (int) id;
        n.status = "01";
        return n;
    }

    private static OrgService serviceWithSharedList(List<OrgNode> shared) {
        AuthStore store = mock(AuthStore.class);
        // 关键：每次调用都返回同一个 List（模拟缓存命中时复用同一批对象）
        when(store.allOrgs()).thenReturn(shared);
        return new OrgService(store, new AuthProperties());
    }

    @Test
    public void 调完树形接口后扁平接口仍返回扁平数据() {
        List<OrgNode> shared = sampleOrgs();
        OrgService service = serviceWithSharedList(shared);

        // 1. 先调扁平接口：正常，children 都是 null
        List<OrgNode> flat1 = service.flat();
        assertEquals(3, flat1.size(), "扁平列表应有 3 个节点");
        for (OrgNode n : flat1) {
            assertNull(n.children, "扁平接口的节点不应带 children，orgId=" + n.orgId);
        }

        // 2. 再调树形接口：1 个根 + 2 个子节点
        List<OrgNode> roots = service.nestedTree();
        assertEquals(1, roots.size(), "应只有 1 个根节点");
        assertEquals(2, roots.get(0).children.size(), "根节点下应有 2 个子节点");

        // 3. 关键断言：树形调用之后，扁平接口依然是扁平的
        List<OrgNode> flat2 = service.flat();
        assertEquals(3, flat2.size(), "扁平列表仍应有 3 个节点（没被树形结果替换）");
        for (OrgNode n : flat2) {
            assertNull(n.children, "树形调用不应污染缓存里的节点，orgId=" + n.orgId + " 却带了 children");
        }

        // 4. 再确认一遍树形接口自己没坏
        List<OrgNode> roots2 = service.nestedTree();
        assertEquals(1, roots2.size());
        assertEquals(2, roots2.get(0).children.size());
    }

    @Test
    public void 树形接口返回的是副本而不是缓存对象() {
        List<OrgNode> shared = sampleOrgs();
        OrgService service = serviceWithSharedList(shared);

        List<OrgNode> roots = service.nestedTree();
        // 树里的节点不能是 store 返回的那批实例，否则挂 children 就会污染
        for (OrgNode n : roots) {
            assertTrue(shared.indexOf(n) < 0,
                    "树形接口必须返回副本，不能直接返回缓存里的实例，orgId=" + n.orgId);
        }
        // 副本要保留全部业务字段
        OrgNode root = roots.get(0);
        assertEquals(1L, root.orgId);
        assertEquals("ORG_ROOT", root.orgCode);
        assertEquals(".1.", root.orgPath);
        assertEquals(1, root.orgLevel);
        assertEquals("01", root.status);
    }

    @Test
    public void 父单位缺失的脏数据当成根节点显示() {
        List<OrgNode> shared = new ArrayList<OrgNode>();
        shared.add(node(1L, "ORG_ROOT", null, ".1.", 1));
        shared.add(node(9L, "ORPHAN", 999L, ".999.9.", 2));  // 父 999 不存在
        OrgService service = serviceWithSharedList(shared);

        List<OrgNode> roots = service.nestedTree();
        assertEquals(2, roots.size(), "孤儿节点应被当成根节点，不能凭空消失");
    }
}
