package com.example.cloud.lab.ai.tool;

import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestTemplate;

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
 */
class MasterDataToolsTest {

    private static final String ORGS = "["
            + "{\"code\":\"C1\",\"name\":\"控股总部\",\"porgCode\":null,\"seq\":\".100008.\","
            + "\"orgType\":\"company\",\"statusDesc\":\"正常\"},"
            + "{\"code\":\"C2\",\"name\":\"财务中心\",\"porgCode\":\"C1\",\"seq\":\".100008.100009.\","
            + "\"orgType\":\"department\",\"statusDesc\":\"正常\"}]";

    private static final String EMPS = "["
            + "{\"code\":\"E10\",\"name\":\"赵六\",\"loginName\":\"zhaoliu2\",\"unitCode\":\"C2\","
            + "\"unitName\":\"财务中心\",\"empStatus\":\"on\"}]";

    /** 用固定 JSON 应答，避免测试依赖真实服务。 */
    private static MasterDataTools tools(final String orgs, final String emps, final String tenures) {
        RestTemplate stub = new RestTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> T getForObject(String url, Class<T> responseType, Object... uriVariables) {
                if (url.endsWith("/orgs")) {
                    return (T) orgs;
                }
                if (url.endsWith("/employees")) {
                    return (T) emps;
                }
                return (T) tenures;
            }
        };
        return new MasterDataTools(stub, "http://stub");
    }

    @Test
    void 空入参时列举全部单位而不是回答没找到() {
        String r = tools(ORGS, EMPS, "{}").findOrg(null);
        assertTrue(r.contains("共有 2 个单位"), r);
        assertTrue(r.contains("控股总部") && r.contains("财务中心"), r);
    }

    @Test
    void 空入参时列举全部员工而不是回答没找到() {
        String r = tools(ORGS, EMPS, "{}").findEmployee("");
        assertTrue(r.contains("共有 1 名员工"), r);
        assertTrue(r.contains("赵六") && r.contains("E10"), r);
    }

    @Test
    void 按编码精确命中() {
        String r = tools(ORGS, EMPS, "{}").findOrg("C2");
        assertTrue(r.contains("财务中心") && r.contains("编码 C2"), r);
    }

    @Test
    void 按名称命中() {
        String r = tools(ORGS, EMPS, "{}").findEmployee("赵六");
        assertTrue(r.contains("工号 E10"), r);
    }

    @Test
    void 整句入参也能命中() {
        // 模型把整句当参数传进来是常态
        assertTrue(tools(ORGS, EMPS, "{}").findOrg("查一下单位 C2 是什么部门").contains("财务中心"));
        assertTrue(tools(ORGS, EMPS, "{}").findEmployee("财务中心下面有哪些人").contains("赵六"));
    }

    @Test
    void 单字符入参不会误命中() {
        // 「C」是所有 C 开头编码的前缀，做包含匹配会随便命中一个，必须要求 >=2 个字符
        String r = tools(ORGS, EMPS, "{}").findOrg("C");
        assertTrue(r.contains("没有找到"), r);
    }

    @Test
    void 查不到时附带现有编码清单() {
        String r = tools(ORGS, EMPS, "{}").findOrg("ZZ9");
        assertTrue(r.contains("现有单位编码") && r.contains("C1"), r);
    }

    @Test
    void 统计任职时要按员工键累加() {
        // /api/masterdata/tenures 返回的是 {"E10":[...]} 这种 Map，不是数组
        String r = tools(ORGS, EMPS, "{\"E10\":[{\"rzCode\":\"R10\"},{\"rzCode\":\"R11\"}]}").summary();
        assertEquals("当前主数据：单位 2 个，员工 1 人，任职记录 2 条。", r);
    }

    @Test
    void 下游异常时返回可读句子而不是抛出() {
        RestTemplate boom = new RestTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> T getForObject(String url, Class<T> responseType, Object... uriVariables) {
                throw new IllegalStateException("connection refused");
            }
        };
        String r = new MasterDataTools(boom, "http://stub").summary();
        assertTrue(r.contains("统计主数据时出错") && r.contains("connection refused"), r);
    }
}
