package com.example.cloud.lab.ai.tool;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 提供给大模型的工具：查主数据（单位 / 员工 / 任职）。
 *
 * <p>这就是"AI 服务"与"业务数据"真正咬合的地方——模型本身不知道公司有哪些单位，
 * 它只能表达"我要查一下 XXX"，由框架把这句话变成对 {@link #findOrg} 的调用，
 * 再把返回值塞回上下文。所以工具方法的返回值必须是**短的、结构化的、幂等的**：
 * 一次返回几百行会让 token 爆掉，而且模型很容易在中段开始丢字段。</p>
 *
 * <p>数据来源是**进程内的样例数据**（{@link #SAMPLE_ORGS} 等），不连任何其它服务：
 * 这个工程是学习工程，工具调用的教学价值在于"模型说一句话 → 框架真的调了 Java 方法 →
 * 返回值被塞回上下文"，而不在于数据存在哪。真实项目里这里可以换成
 * {@code RestTemplate} 走服务发现、或查库、或调别人的 API，方法签名和 {@code @Tool}
 * 注解都不用改。</p>
 *
 * <p>失败一律返回「没查到」而不是抛异常：工具抛异常会让整轮对话 500，
 * 而"这个单位不存在"本身就是模型需要的答案。这也意味着工具的返回值必须是
 * 人类可读的句子而不是 JSON——模型对自然语言更稳，而且日志里直接能看懂。</p>
 */
public class MasterDataTools {

    private static final Logger log = LoggerFactory.getLogger(MasterDataTools.class);

    /** 样例单位：结构与主数据平台 /api/masterdata/orgs 的返回逐字段一致。 */
    static final String SAMPLE_ORGS = "["
            + "{\"code\":\"C1\",\"name\":\"控股总部\",\"porgCode\":null,\"seq\":\".100008.\","
            + "\"orgType\":\"company\",\"statusDesc\":\"正常\"},"
            + "{\"code\":\"C2\",\"name\":\"财务中心\",\"porgCode\":\"C1\",\"seq\":\".100008.100009.\","
            + "\"orgType\":\"department\",\"statusDesc\":\"正常\"},"
            + "{\"code\":\"C3\",\"name\":\"技术研发中心\",\"porgCode\":\"C1\",\"seq\":\".100008.100010.\","
            + "\"orgType\":\"department\",\"statusDesc\":\"正常\"}]";

    /** 样例员工。 */
    static final String SAMPLE_EMPLOYEES = "["
            + "{\"code\":\"E10\",\"name\":\"赵六\",\"loginName\":\"zhaoliu2\",\"unitCode\":\"C2\","
            + "\"unitName\":\"财务中心\",\"empStatus\":\"on\"},"
            + "{\"code\":\"E11\",\"name\":\"孙七\",\"loginName\":\"sunqi\",\"unitCode\":\"C3\","
            + "\"unitName\":\"技术研发中心\",\"empStatus\":\"on\"}]";

    /** 样例任职：以员工工号为键的 Map，结构与 /api/masterdata/tenures 一致。 */
    static final String SAMPLE_TENURES = "{"
            + "\"E10\":[{\"rzCode\":\"R10\",\"orgName\":\"财务中心\",\"jobName\":\"会计\"},"
            + "{\"rzCode\":\"R11\",\"orgName\":\"控股总部\",\"jobName\":\"主管\"}],"
            + "\"E11\":[{\"rzCode\":\"R12\",\"orgName\":\"技术研发中心\",\"jobName\":\"工程师\"}]}";

    private final String orgsJson;
    private final String employeesJson;
    private final String tenuresJson;

    /** 默认构造：使用内置样例数据，不依赖任何外部服务。 */
    public MasterDataTools() {
        this(SAMPLE_ORGS, SAMPLE_EMPLOYEES, SAMPLE_TENURES);
    }

    /**
     * 用自定义数据构造，便于测试"查不到 / 数据损坏"等分支。
     * 三个参数都是 JSON 字符串，格式与样例一致。
     */
    public MasterDataTools(String orgsJson, String employeesJson, String tenuresJson) {
        this.orgsJson = orgsJson;
        this.employeesJson = employeesJson;
        this.tenuresJson = tenuresJson;
    }

    @Tool("按单位编码或单位名称查询内部单位，返回单位编码、名称、上级单位与状态")
    public String findOrg(String codeOrName) {
        try {
            JSONArray orgs = JSON.parseArray(orgsJson);
            if (orgs == null || orgs.isEmpty()) {
                return "主数据里还没有任何单位。";
            }
            String key = codeOrName == null ? "" : codeOrName.trim();
            if (key.isEmpty()) {
                // 模型偶尔会把参数名写错（例如传 {"limit":0} 而不是 {"codeOrName":"C2"}），
                // 于是这里收到 null。此时把全部单位列出来，比回答「没有找到『』」有用得多：
                // 用户问"有多少个单位"这类统计问题时，这正是他想要的答案。
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < orgs.size(); i++) {
                    if (i > 0) {
                        sb.append("；");
                    }
                    JSONObject o = orgs.getJSONObject(i);
                    sb.append(o.getString("name")).append("（编码 ").append(o.getString("code")).append("）");
                }
                return "主数据里共有 " + orgs.size() + " 个单位：" + sb;
            }
            JSONObject o = matchByNameOrCode(orgs, key);
            if (o != null) {
                return "单位：" + o.getString("name") + "（编码 " + o.getString("code")
                        + "，上级编码 " + nullToDash(o.getString("porgCode"))
                        + "，层级路径 " + nullToDash(o.getString("seq"))
                        + "，类型 " + nullToDash(o.getString("orgType"))
                        + "，状态 " + nullToDash(o.getString("statusDesc")) + "）";
            }
            return "没有找到编码或名称为「" + key + "」的单位。现有单位编码："
                    + codesOf(orgs, "code");
        } catch (Exception e) {
            log.warn("[AI-TOOL] findOrg 失败，key={}，原因={}", codeOrName, e.getMessage());
            return "查询单位时出错：" + e.getMessage();
        }
    }

    @Tool("按员工工号或姓名查询员工，返回工号、姓名、登录名、所属单位与在职状态；也可传单位编码或单位名称，返回该单位下的员工名单")
    public String findEmployee(String codeOrName) {
        try {
            JSONArray emps = JSON.parseArray(employeesJson);
            if (emps == null || emps.isEmpty()) {
                return "主数据里还没有任何员工。";
            }
            String key = codeOrName == null ? "" : codeOrName.trim();
            if (key.isEmpty()) {
                // 同上：模型把参数名写错时（如 {"limit":0}），列举全部员工比回答「没有找到『』」有用。
                // 「主数据里有多少个员工」这类问题被模型误派给 findEmployee 时，用户也能拿到答案。
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < emps.size(); i++) {
                    if (i > 0) {
                        sb.append("；");
                    }
                    JSONObject e = emps.getJSONObject(i);
                    sb.append(e.getString("name")).append("（工号 ").append(e.getString("code"))
                            .append("，单位 ").append(nullToDash(e.getString("unitName")))
                            .append("，在职状态 ").append(nullToDash(e.getString("empStatus"))).append("）");
                }
                return "主数据里共有 " + emps.size() + " 名员工：" + sb;
            }

            // 先按人找：精确相等优先，其次双向包含。
            // 包含匹配是必要的：模型的入参经常是「财务部下面有哪些人」这种整句，
            // 要求它把参数抠得干干净净不现实，宽松匹配比报"没找到"有用得多。
            JSONObject hit = matchByNameOrCode(emps, key);
            if (hit != null) {
                return "员工：" + hit.getString("name") + "（工号 " + hit.getString("code")
                        + "，登录名 " + nullToDash(hit.getString("loginName"))
                        + "，单位 " + nullToDash(hit.getString("unitName"))
                        + "，在职状态 " + nullToDash(hit.getString("empStatus")) + "）";
            }

            // 没命中人，再看是不是在问某个单位下的人：「财务部下面有哪些人」
            JSONArray orgs = JSON.parseArray(orgsJson);
            JSONObject org = matchByNameOrCode(orgs, key);
            if (org != null) {
                String orgCode = org.getString("code");
                StringBuilder sb = new StringBuilder();
                int n = 0;
                for (int i = 0; i < emps.size(); i++) {
                    JSONObject e = emps.getJSONObject(i);
                    if (orgCode != null && orgCode.equals(e.getString("unitCode"))) {
                        if (n > 0) {
                            sb.append("；");
                        }
                        sb.append(e.getString("name")).append("（工号 ").append(e.getString("code"))
                                .append("，在职状态 ").append(nullToDash(e.getString("empStatus"))).append("）");
                        n++;
                    }
                }
                if (n == 0) {
                    return "单位「" + org.getString("name") + "」下暂无员工。";
                }
                return "单位「" + org.getString("name") + "」下的员工共 " + n + " 人：" + sb;
            }

            return "没有找到工号或姓名为「" + key + "」的员工。现有工号："
                    + codesOf(emps, "code");
        } catch (Exception e) {
            log.warn("[AI-TOOL] findEmployee 失败，key={}，原因={}", codeOrName, e.getMessage());
            return "查询员工时出错：" + e.getMessage();
        }
    }

    @Tool("统计主数据里当前有多少个单位、多少个员工、多少条任职记录")
    public String summary() {
        try {
            JSONArray orgs = JSON.parseArray(orgsJson);
            JSONArray emps = JSON.parseArray(employeesJson);
            // 任职是 {"E10":[ {...}, ... ]} 这种"以员工为键"的 Map，
            // 不是数组，所以要按键累加；直接当数组解析会抛 ClassCastException。
            JSONObject tenureMap = JSON.parseObject(tenuresJson);
            int tenureCount = 0;
            if (tenureMap != null) {
                for (String empCode : tenureMap.keySet()) {
                    JSONArray rows = tenureMap.getJSONArray(empCode);
                    tenureCount += rows == null ? 0 : rows.size();
                }
            }
            return "当前主数据：单位 " + size(orgs) + " 个，员工 " + size(emps) + " 人，任职记录 "
                    + tenureCount + " 条。";
        } catch (Exception e) {
            log.warn("[AI-TOOL] summary 失败，原因={}", e.getMessage());
            return "统计主数据时出错：" + e.getMessage();
        }
    }

    /** 直连工具（不经模型），供接口层做连通性验证与排查。 */
    public String invoke(String toolName, String arg) {
        if ("findOrg".equals(toolName)) {
            return findOrg(arg);
        }
        if ("findEmployee".equals(toolName)) {
            return findEmployee(arg);
        }
        if ("summary".equals(toolName)) {
            return summary();
        }
        return "未知工具：" + toolName + "（可选 findOrg / findEmployee / summary）";
    }

    private static String codesOf(JSONArray arr, String field) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.size(); i++) {
            if (sb.length() > 0) {
                sb.append("、");
            }
            sb.append(arr.getJSONObject(i).getString(field));
        }
        return sb.toString();
    }

    /**
     * 在数组里按 code / name 找一条，三级优先：完全相等 → 入参包含字段值 → 字段值包含入参。
     *
     * <p>为什么不能只做 equals：模型传进来的参数经常是整句或带修饰词
     * （「财务部下面有哪些人」「查一下单位 A2」），要求模型把参数抠干净不现实。
     * 宽松匹配的代价是可能误命中，所以顺序严格从紧到松，且只在名字足够长（>=2）时才做包含，
     * 避免用「A」这种单字符去匹配所有以 A 开头的编码。</p>
     */
    private static JSONObject matchByNameOrCode(JSONArray arr, String key) {
        if (arr == null || key == null || key.isEmpty()) {
            return null;
        }
        for (int i = 0; i < arr.size(); i++) {
            JSONObject o = arr.getJSONObject(i);
            if (key.equals(o.getString("code")) || key.equals(o.getString("name"))) {
                return o;
            }
        }
        for (int i = 0; i < arr.size(); i++) {
            JSONObject o = arr.getJSONObject(i);
            String code = o.getString("code");
            String name = o.getString("name");
            if (code != null && code.length() >= 2 && key.contains(code)) {
                return o;
            }
            if (name != null && name.length() >= 2 && key.contains(name)) {
                return o;
            }
        }
        for (int i = 0; i < arr.size(); i++) {
            JSONObject o = arr.getJSONObject(i);
            String code = o.getString("code");
            String name = o.getString("name");
            if (code != null && key.length() >= 2 && code.contains(key)) {
                return o;
            }
            if (name != null && key.length() >= 2 && name.contains(key)) {
                return o;
            }
        }
        return null;
    }

    private static int size(JSONArray arr) {
        return arr == null ? 0 : arr.size();
    }

    private static String nullToDash(String v) {
        return v == null || v.isEmpty() ? "-" : v;
    }
}
