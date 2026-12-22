package com.example.cloud.lab.ai.tool;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 锁住工具的三条约定，都是这次联调踩出来的：
 *
 * <ol>
 *   <li><b>工具永不抛异常</b>：抛了会让整轮对话 500，而"没查到"本身就是模型需要的答案；</li>
 *   <li><b>入参为空时列举全部</b>：小模型会把参数名写错（实测 qwen2.5:1.5b 问
 *       「主数据里有多少个员工」时给了 {@code findEmployee({"limit":0})}），
 *       此时回答"没有找到工号或姓名为「」的员工"对用户毫无意义；</li>
 *   <li><b>宽松匹配但不误命中单字符</b>：模型常把整句当参数传进来。</li>
 * </ol>
 *
 * <p>数据现在是进程内的样例数据（{@code SAMPLE_*}），不连任何服务；
 * 下面大多数用例直接用默认构造，只在要模拟"数据损坏"时传自定义 JSON。</p>
 */
class MasterDataToolsTest {

    private static final MasterDataTools TOOLS = new MasterDataTools();

    @Test
    void 空入参时列举全部单位而不是回答没找到() {
        String r = TOOLS.findOrg(null);
        assertTrue(r.contains("共有 3 个单位"), r);
        assertTrue(r.contains("控股总部") && r.contains("财务中心") && r.contains("技术研发中心"), r);
    }

    @Test
    void 空入参时列举全部员工而不是回答没找到() {
        String r = TOOLS.findEmployee("");
        assertTrue(r.contains("共有 2 名员工"), r);
        assertTrue(r.contains("赵六") && r.contains("E10"), r);
        assertTrue(r.contains("孙七") && r.contains("E11"), r);
    }

    @Test
    void 按编码精确命中() {
        String r = TOOLS.findOrg("C2");
        assertTrue(r.contains("财务中心") && r.contains("编码 C2"), r);
    }

    @Test
    void 按名称命中() {
        String r = TOOLS.findEmployee("赵六");
        assertTrue(r.contains("工号 E10"), r);
    }

    @Test
    void 整句入参也能命中() {
        // 模型把整句当参数传进来是常态
        assertTrue(TOOLS.findOrg("查一下单位 C2 是什么部门").contains("财务中心"));
        assertTrue(TOOLS.findEmployee("财务中心下面有哪些人").contains("赵六"));
    }

    @Test
    void 单字符入参不会误命中() {
        // 「C」是所有 C 开头编码的前缀，做包含匹配会随便命中一个，必须要求 >=2 个字符
        String r = TOOLS.findOrg("C");
        assertTrue(r.contains("没有找到"), r);
    }

    @Test
    void 查不到时附带现有编码清单() {
        String r = TOOLS.findOrg("ZZ9");
        assertTrue(r.contains("现有单位编码") && r.contains("C1"), r);
    }

    @Test
    void 统计任职时要按员工键累加() {
        String r = TOOLS.summary();
        assertEquals("当前主数据：单位 3 个，员工 2 人，任职记录 3 条。", r);
    }

    @Test
    void 数据损坏时返回可读句子而不是抛出() {
        MasterDataTools broken = new MasterDataTools("not json", "[]", "{}");
        String r = broken.summary();
        assertTrue(r.contains("统计主数据时出错"), r);
    }

    @Test
    void 没有数据时给出空态而不是异常() {
        MasterDataTools empty = new MasterDataTools("[]", "[]", "{}");
        assertEquals("主数据里还没有任何单位。", empty.findOrg("C1"));
        assertEquals("主数据里还没有任何员工。", empty.findEmployee("E10"));
        assertEquals("当前主数据：单位 0 个，员工 0 人，任职记录 0 条。", empty.summary());
    }
}
