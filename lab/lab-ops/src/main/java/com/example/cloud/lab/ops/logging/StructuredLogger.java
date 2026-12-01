package com.example.cloud.lab.ops.logging;

import com.alibaba.fastjson.JSON;
import com.example.cloud.lab.ops.config.OpsProperties;
import com.example.cloud.lab.ops.tracing.Trace;
import com.example.cloud.lab.ops.tracing.TraceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 结构化日志器：把一条日志输出成<b>单行 JSON</b>，同时留一份在内存环形缓冲里供页面查看。
 *
 * <pre>
 * {"ts":"2026-01-01 12:00:00.123","level":"INFO","traceId":"4bf92f35...","spanId":"00f067aa...",
 *  "logger":"ops.log","msg":"order created","kv":{"orderId":"A001","costMs":42}}
 * </pre>
 *
 * <p><b>为什么生产必须用 JSON 日志（而不是 {@code log.info("order " + id + " created")}）</b>：
 * <ul>
 *   <li><b>可被机器解析</b>：Filebeat / Fluent Bit / Loki / Vector 都能直接按 JSON 字段切分，
 *       不需要为每种日志格式写正则。写正则这件事一旦上线就再也改不动了——
 *       某天有人多加一个字段，日志采集就静默断了。</li>
 *   <li><b>字段可检索</b>：Kibana / Loki 里可以写 {@code kv.orderId="A001"} 精确过滤，
 *       而纯文本只能全文搜索，命中一堆误报。</li>
 *   <li><b>便于统一字段</b>：traceId / spanId / service / level 是固定字段，
 *       所有服务的日志能被同一套看板聚合。这就是 ELK 体系里「日志规范化」的价值。</li>
 *   <li><b>多行变单行</b>：异常栈默认是多行的，日志采集按行读会把一条异常拆成 N 条。
 *       结构化日志应该把 {@code error.stack} 放进一个字段（JSON 里 {@code \n} 自动转义成
 *       一个字面量，整条日志仍然是一行）。</li>
 * </ul></p>
 *
 * <p><b>日志级别的正确用法</b>（写错级别比不打日志更糟——它会淹没真正的告警）：
 * <ul>
 *   <li><b>ERROR</b>：需要<b>人</b>来处理的事。系统挂了、数据不一致、依赖不可用。
 *       每一条 ERROR 都应该能对应到一个可能的电话/工单。如果 ERROR 里出现了
 *       「用户输入错了」这种业务校验失败，说明级别定错了，告警会被噪声淹没。</li>
 *   <li><b>WARN</b>：可能有问题、但系统还能自己处理。重试成功、降级命中、慢查询。
 *       常见事故是 WARN 打太多（比如每次重试都打），最后没人看。</li>
 *   <li><b>INFO</b>：关键业务节点。一次请求 1~3 条，用来还原「发生了什么」。
 *       反面教材：在 for 循环里打 INFO，QPS 一高日志量能把磁盘写满。</li>
 *   <li><b>DEBUG</b>：只在排查时临时打开（配合 {@code logging.level.xxx=debug}，
 *       或者用动态调级别接口，不用重启）。生产默认关。</li>
 * </ul></p>
 *
 * <p><b>日志里绝对不能出现的东西</b>（这是合规红线，不是建议）：
 * 密码 / 密钥 / token / Cookie / Authorization 头、身份证号、银行卡号（连后四位也不建议）、
 * 手机号（要打就脱敏成 138****1234）、完整请求体里的个人隐私字段。
 * 事故复盘时最常见的二次伤害就是「日志里翻到了明文密码，而日志已经被同步到 ES 上了」。
 * <b>日志系统的访问权限往往比数据库松得多</b>，这一点最容易被忽略。</p>
 */
@Component
public class StructuredLogger {

    /** 真正输出的 SLF4J logger，名字用真实类名便于 logback 里按来源过滤 */
    private static final Logger LOG = LoggerFactory.getLogger("ops.structured");

    private final int capacity;
    private final List<String> ring;
    private final List<Map<String, Object>> ringMd;
    private int cursor;
    private int filled;
    private long total;

    public StructuredLogger(OpsProperties props) {
        this.capacity = Math.max(16, props.getLogRingSize());
        this.ring = new ArrayList<String>(this.capacity);
        this.ringMd = new ArrayList<Map<String, Object>>(this.capacity);
        for (int i = 0; i < this.capacity; i++) {
            ring.add(null);
            ringMd.add(null);
        }
    }

    /**
     * 打一条结构化日志。
     *
     * @param level 大小写不敏感：info / warn / error / debug
     * @param msg   人类可读的消息（<b>不要</b>把变量拼进 msg，放进 kv）
     * @param kv    结构化字段。key 用小写点分（{@code db.rows}、{@code order.id}），
     *              值尽量用字符串或数字，不要塞大对象
     * @return 生成的那条 JSON 的 Map 形式（页面直接展示）
     */
    public Map<String, Object> log(String level, String msg, Map<String, Object> kv) {
        String lv = normalizeLevel(level);
        Trace t = TraceContext.current();

        Map<String, Object> line = new LinkedHashMap<String, Object>();
        // ts 用 ISO-ish 的本地时间字符串：人看得懂、ES 也能按 keyword 排序
        line.put("ts", nowString());
        line.put("level", lv);
        // traceId / spanId 从 ThreadLocal 取，这样日志和链路天然能对上——
        // 这就是「日志-链路-指标三件套」里最重要的一条关联：靠 traceId 把日志和 span 串起来
        line.put("traceId", t == null ? "-" : t.traceId);
        line.put("spanId", t == null ? "-" : t.spanId);
        line.put("logger", "ops.log");
        line.put("service", "lab-ops");
        line.put("thread", Thread.currentThread().getName());
        line.put("msg", msg == null ? "" : msg);
        line.put("kv", kv == null ? new LinkedHashMap<String, Object>() : kv);

        // fastjson 的 toJSONString 会把换行等控制字符转义，保证「整条日志一行」
        String json = JSON.toJSONString(line);

        // ① 走 SLF4J 输出到控制台/文件（真实落地就是 logback 的 appender）
        emit(lv, json);
        // ② 存进环形缓冲，供 /ops/log/recent 页面查看
        store(json, line);
        return line;
    }

    public Map<String, Object> log(String level, String msg) {
        return log(level, msg, null);
    }

    /** 便捷方法：直接打 INFO */
    public Map<String, Object> info(String msg, Map<String, Object> kv) {
        return log("INFO", msg, kv);
    }

    /** 按级别分发到对应的 SLF4J 方法。这里不用 logger.atLevel()（那是 Log4j2 / 新 slf4j 的写法）。 */
    private void emit(String lv, String json) {
        if ("ERROR".equals(lv)) {
            LOG.error(json);
        } else if ("WARN".equals(lv)) {
            LOG.warn(json);
        } else if ("DEBUG".equals(lv)) {
            LOG.debug(json);
        } else {
            LOG.info(json);
        }
    }

    private synchronized void store(String json, Map<String, Object> md) {
        ring.set(cursor, json);
        ringMd.set(cursor, md);
        cursor = (cursor + 1) % capacity;
        if (filled < capacity) {
            filled++;
        }
        total++;
    }

    /**
     * 最近的日志行，<b>新的在前</b>。
     *
     * @param limit ≤0 表示全部
     * @param withRaw true 时带上原始 JSON 字符串（页面要展示"真实落地形态"，所以需要）
     */
    public synchronized List<Map<String, Object>> recent(int limit, boolean withRaw) {
        int max = (limit <= 0 || limit > filled) ? filled : limit;
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>(max);
        for (int i = 1; i <= max; i++) {
            int idx = ((cursor - i) % capacity + capacity) % capacity;
            Map<String, Object> md = ringMd.get(idx);
            if (md == null) {
                continue;
            }
            Map<String, Object> copy = new LinkedHashMap<String, Object>(md);
            if (withRaw) {
                copy.put("raw", ring.get(idx));
            }
            out.add(copy);
        }
        return out;
    }

    public List<Map<String, Object>> recent(int limit) {
        return recent(limit, false);
    }

    public synchronized int size() {
        return filled;
    }

    public synchronized long total() {
        return total;
    }

    public int capacity() {
        return capacity;
    }

    /** 统一级别名，非法值降级为 INFO（日志级别写错不该让业务报错） */
    public static String normalizeLevel(String level) {
        if (level == null) {
            return "INFO";
        }
        String s = level.trim().toUpperCase();
        if ("ERROR".equals(s) || "WARN".equals(s) || "DEBUG".equals(s) || "TRACE".equals(s)) {
            return s;
        }
        return "INFO";
    }

    private static String nowString() {
        // SimpleDateFormat 不是线程安全的，必须每次新建（或换 DateTimeFormatter）。
        // 这个坑在热路径上被踩过无数次：静态共享一个 SDF，高并发下会输出错乱时间、甚至 NPE。
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
        return sdf.format(new java.util.Date());
    }
}
