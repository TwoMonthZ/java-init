package com.example.cloud.lab.ops.metrics;

import com.example.cloud.lab.ops.config.OpsProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 指标注册表：本进程内所有指标的<b>唯一存放处</b>，也是「把指标翻译成 Prometheus 文本」的地方。
 *
 * <p><b>这个类在模仿谁</b>：Micrometer 的 {@code MeterRegistry}。
 * Spring Boot Actuator 帮你做的就是——注册表 + 自动埋点（HTTP、JDBC、线程池、JVM）
 * + {@code /actuator/prometheus} 这一个文本 endpoint。本实验把这个中间层拆开，
 * 让你看清：<b>指标本质上就是「一个有名字、带标签的数值」，加一个文本编码格式而已</b>。</p>
 *
 * <p><b>四种类型的语义区别</b>（这也是 Prometheus 的四种基本类型）：
 * <ol>
 *   <li><b>Counter 只增</b>：回答「一共多少次」。用 {@code rate()} 求每秒速率。
 *       不能减，因为「变小」这个信号被保留给「进程重启」。</li>
 *   <li><b>Gauge 快照</b>：回答「现在多少」。可上可下，只对瞬时值有意义。</li>
 *   <li><b>Histogram 服务端分桶</b>：导出 {@code _bucket} 累积计数，<b>可跨实例相加</b>，
 *       服务端算分位数。代价是精度受桶边界限制。</li>
 *   <li><b>Summary 客户端算分位</b>：导出 {@code {quantile="0.99"}}，<b>不可合并</b>。
 *       本实验的 {@link Timer} 就是 Summary 的语义（客户端算 P50/P90/P99）。</li>
 * </ol>
 * 所以同一份请求耗时我们<b>两个都记</b>：Timer 给页面看实时 P99，Histogram 给
 * Prometheus 做跨实例聚合。这不是重复劳动，是两种用途。</p>
 *
 * <p><b>高基数标签是 Prometheus 的头号杀手</b>：每个「指标名 + 一组标签值」是一条独立的时间序列。
 * 如果把 {@code userId} 当标签，10 万用户就是 10 万条序列，Prometheus 的内存与抓取体积
 * 直接爆炸（运维管这叫「基数爆炸 / cardinality explosion」）。所以本工程的约定是：
 * <b>标签只能是低基数的枚举</b>——path 用路由模板（{@code /ops/deploy/scripts/{name}}）
 * 而不是真实 URL，status 只有几十个值，instance 由 Prometheus 自己加。
 * {@link MetricsFilter} 里的 {@code MAX_PATHS} 就是这条约定的代码化护栏。</p>
 *
 * <p><b>为什么同时提供 Spring 单例和 {@link #getInstance()} 静态口</b>：
 * 埋点代码常常写在「不是 Spring 管的类」里（工具类、静态方法、线程池的 ThreadFactory）。
 * 所以注册表在构造时把自己挂到静态字段上。这是一个刻意的折中——静态可变状态在测试里
 * 很难隔离，如果这个类要写单元测试，应该改成全部注入而不是保留静态口。</p>
 */
@Component
public class MetricsRegistry {

    /** 静态实例：给非 Spring 管理代码用的逃生口，见类注释 */
    private static volatile MetricsRegistry instance;

    private final OpsProperties props;

    private final ConcurrentHashMap<String, Counter> counters = new ConcurrentHashMap<String, Counter>();
    private final ConcurrentHashMap<String, Gauge> gauges = new ConcurrentHashMap<String, Gauge>();
    private final ConcurrentHashMap<String, Timer> timers = new ConcurrentHashMap<String, Timer>();
    private final ConcurrentHashMap<String, Histogram> histograms = new ConcurrentHashMap<String, Histogram>();

    /** 指标名 -> HELP 文案。Prometheus 的 # HELP 行就来自这里 */
    private final ConcurrentHashMap<String, String> helps = new ConcurrentHashMap<String, String>();

    /**
     * 抓取前要执行的「取数回调」（拉模式）。
     * Prometheus 是 pull 模型：它来抓的那一刻才去问 JVM 现在多少内存，
     * 而不是让 JVM 每秒推一次。Gauge 用 set() 的写法必须配合这个回调，
     * 否则值会永远停在最后一次 set 的时刻。
     */
    private final List<Runnable> gaugeRefreshers = new CopyOnWriteArrayList<Runnable>();

    /** 统计调用次数，给 /ops/state 的 metricsCount 用（指标种类数） */
    private final AtomicLong scrapes = new AtomicLong(0L);

    public MetricsRegistry(OpsProperties props) {
        this.props = props;
        instance = this;
    }

    public static MetricsRegistry getInstance() {
        MetricsRegistry r = instance;
        if (r == null) {
            throw new IllegalStateException("MetricsRegistry 尚未初始化（Spring 容器还没起来？）");
        }
        return r;
    }

    /** 供 Spring 之外的地方判断是否可用，避免 getInstance() 抛异常 */
    public static boolean available() {
        return instance != null;
    }

    // ------------------------------------------------------------------
    // 创建 / 获取指标（get-or-create，所以调用方不必自己缓存引用）
    // ------------------------------------------------------------------

    public Counter counter(String name, Map<String, String> labels) {
        String key = key(name, labels);
        Counter c = counters.get(key);
        if (c == null) {
            Counter created = new Counter(name, labels);
            c = counters.putIfAbsent(key, created);
            if (c == null) {
                c = created;
            }
        }
        return c;
    }

    public Counter counter(String name) {
        return counter(name, Collections.<String, String>emptyMap());
    }

    public Counter counter(String name, String k, String v) {
        return counter(name, labels(k, v));
    }

    public Counter counter(String name, String k1, String v1, String k2, String v2) {
        return counter(name, labels(k1, v1, k2, v2));
    }

    public Gauge gauge(String name, Map<String, String> labels) {
        String key = key(name, labels);
        Gauge g = gauges.get(key);
        if (g == null) {
            Gauge created = new Gauge(name, labels);
            g = gauges.putIfAbsent(key, created);
            if (g == null) {
                g = created;
            }
        }
        return g;
    }

    public Gauge gauge(String name) {
        return gauge(name, Collections.<String, String>emptyMap());
    }

    public Gauge gauge(String name, String k, String v) {
        return gauge(name, labels(k, v));
    }

    public Timer timer(String name, Map<String, String> labels) {
        String key = key(name, labels);
        Timer t = timers.get(key);
        if (t == null) {
            Timer created = new Timer(name, labels, props.getMetricsRingSize());
            t = timers.putIfAbsent(key, created);
            if (t == null) {
                t = created;
            }
        }
        return t;
    }

    public Timer timer(String name) {
        return timer(name, Collections.<String, String>emptyMap());
    }

    public Timer timer(String name, String k, String v) {
        return timer(name, labels(k, v));
    }

    public Timer timer(String name, String k1, String v1, String k2, String v2) {
        return timer(name, labels(k1, v1, k2, v2));
    }

    public Histogram histogram(String name, Map<String, String> labels) {
        String key = key(name, labels);
        Histogram h = histograms.get(key);
        if (h == null) {
            Histogram created = new Histogram(name, labels);
            h = histograms.putIfAbsent(key, created);
            if (h == null) {
                h = created;
            }
        }
        return h;
    }

    public Histogram histogram(String name) {
        return histogram(name, Collections.<String, String>emptyMap());
    }

    public Histogram histogram(String name, String k, String v) {
        return histogram(name, labels(k, v));
    }

    public Histogram histogram(String name, String k1, String v1, String k2, String v2) {
        return histogram(name, labels(k1, v1, k2, v2));
    }

    /** 给指标写 HELP 文案（幂等，重复调用无副作用） */
    public void describe(String name, String help) {
        helps.put(name, help);
    }

    // ------------------------------------------------------------------
    // 取数回调（拉模式）
    // ------------------------------------------------------------------

    /** 注册一个「抓取前先刷新」的回调，比如把 JVM 堆用量写进 Gauge */
    public void onScrape(Runnable refresher) {
        if (refresher != null) {
            gaugeRefreshers.add(refresher);
        }
    }

    /** 触发所有回调。任何回调抛异常都不能影响整次抓取。 */
    public void refreshGauges() {
        for (Runnable r : gaugeRefreshers) {
            try {
                r.run();
            } catch (Exception ignore) {
                // 单个回调失败只丢这一个 gauge 的准确性，不能让整个 /metrics 抓取失败
            }
        }
    }

    // ------------------------------------------------------------------
    // 导出：JSON 快照
    // ------------------------------------------------------------------

    /** 指标种类数（Counter + Gauge + Timer + Histogram 的条数），给 /ops/state 用 */
    public int size() {
        return counters.size() + gauges.size() + timers.size() + histograms.size();
    }

    public long scrapeCount() {
        return scrapes.get();
    }

    /**
     * 导出全部指标的 JSON 结构。
     *
     * <p>注意每类都带上 {@code key}（{@code name{labels}} 形式）：页面拿它作为 Timer 详情接口的入参，
     * 也方便人工核对「这条序列到底是谁」。</p>
     */
    public Map<String, Object> snapshot() {
        refreshGauges();
        Map<String, Object> out = new LinkedHashMap<String, Object>();

        List<Map<String, Object>> cs = new ArrayList<Map<String, Object>>();
        for (Counter c : new TreeMap<String, Counter>(counters).values()) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("name", c.getName());
            m.put("key", c.getKey());
            m.put("labels", c.getLabels());
            m.put("value", c.count());
            cs.add(m);
        }
        out.put("counters", cs);

        List<Map<String, Object>> gs = new ArrayList<Map<String, Object>>();
        for (Gauge g : new TreeMap<String, Gauge>(gauges).values()) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("name", g.getName());
            m.put("key", g.getKey());
            m.put("labels", g.getLabels());
            m.put("value", g.get());
            gs.add(m);
        }
        out.put("gauges", gs);

        List<Map<String, Object>> ts = new ArrayList<Map<String, Object>>();
        for (Timer t : new TreeMap<String, Timer>(timers).values()) {
            ts.add(timerView(t));
        }
        out.put("timers", ts);

        List<Map<String, Object>> hs = new ArrayList<Map<String, Object>>();
        for (Histogram h : new TreeMap<String, Histogram>(histograms).values()) {
            hs.add(histogramView(h));
        }
        out.put("histograms", hs);

        Map<String, Object> totals = new LinkedHashMap<String, Object>();
        totals.put("counters", cs.size());
        totals.put("gauges", gs.size());
        totals.put("timers", ts.size());
        totals.put("histograms", hs.size());
        totals.put("all", size());
        out.put("totals", totals);
        return out;
    }

    public Map<String, Object> timerView(Timer t) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", t.getName());
        m.put("key", t.getKey());
        m.put("labels", t.getLabels());
        m.put("count", t.count());
        m.put("samples", t.sampleCount());
        m.put("meanMs", round3(t.meanMillis()));
        m.put("p50Ms", round3(t.p50()));
        m.put("p90Ms", round3(t.p90()));
        m.put("p99Ms", round3(t.p99()));
        m.put("maxMs", round3(t.maxMillis()));
        m.put("totalMs", round3(t.totalMillis()));
        return m;
    }

    public Map<String, Object> histogramView(Histogram h) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", h.getName());
        m.put("key", h.getKey());
        m.put("labels", h.getLabels());
        m.put("count", h.count());
        m.put("meanMs", round3(h.meanMs()));
        m.put("sumMs", round3(h.sumMs()));
        long[] bounds = h.getBounds();
        long[] cum = h.cumulativeCounts();
        long[] raw = h.rawCounts();
        List<Map<String, Object>> buckets = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < cum.length; i++) {
            Map<String, Object> b = new LinkedHashMap<String, Object>();
            b.put("le", h.boundLabel(i));
            b.put("cumulative", cum[i]);
            b.put("count", raw[i]);
            buckets.add(b);
        }
        m.put("buckets", buckets);
        return m;
    }

    // ------------------------------------------------------------------
    // 导出：Prometheus exposition format（文本）
    // ------------------------------------------------------------------

    /**
     * 生成 Prometheus 抓取用的文本格式。
     *
     * <p>格式规则（对齐 exposition format 0.0.4）：
     * <pre>
     * # HELP 指标名 一句话说明
     * # TYPE 指标名 counter|gauge|histogram|summary
     * 指标名{标签="值"} 数值
     * </pre>
     * 一个指标块里 HELP/TYPE 只能出现一次；系列之间空行可选。
     * {@code +Inf} 桶必须有，且等于 {@code _count}。</p>
     *
     * <p>能直接把这个输出贴给 Prometheus：{@code curl :8189/ops/metrics/prometheus}，
     * 然后在 prometheus.yml 里写 scrape_configs 指向它即可。</p>
     */
    public String prometheusText() {
        refreshGauges();
        scrapes.incrementAndGet();
        StringBuilder sb = new StringBuilder(4096);

        // 按指标名分组输出，保证 HELP/TYPE 只出现一次
        Map<String, List<Counter>> counterGroups = groupByName(new ArrayList<Counter>(counters.values()));
        for (Map.Entry<String, List<Counter>> e : counterGroups.entrySet()) {
            String name = sanitizeName(e.getKey());
            help(sb, name, helps.get(e.getKey()), "counter");
            type(sb, name, "counter");
            for (Counter c : e.getValue()) {
                sb.append(name).append(labelStr(c.getLabels(), null, null))
                        .append(' ').append(c.count()).append('\n');
            }
            sb.append('\n');
        }

        Map<String, List<Gauge>> gaugeGroups = groupByName(new ArrayList<Gauge>(gauges.values()));
        for (Map.Entry<String, List<Gauge>> e : gaugeGroups.entrySet()) {
            String name = sanitizeName(e.getKey());
            help(sb, name, helps.get(e.getKey()), "gauge");
            type(sb, name, "gauge");
            for (Gauge g : e.getValue()) {
                sb.append(name).append(labelStr(g.getLabels(), null, null))
                        .append(' ').append(g.get()).append('\n');
            }
            sb.append('\n');
        }

        // Histogram：_bucket{le=...} 累积 + _sum + _count
        Map<String, List<Histogram>> histoGroups = groupByName(new ArrayList<Histogram>(histograms.values()));
        for (Map.Entry<String, List<Histogram>> e : histoGroups.entrySet()) {
            String name = sanitizeName(e.getKey());
            help(sb, name, helps.get(e.getKey()), "histogram");
            type(sb, name, "histogram");
            for (Histogram h : e.getValue()) {
                long[] cum = h.cumulativeCounts();
                for (int i = 0; i < cum.length; i++) {
                    sb.append(name).append("_bucket")
                            .append(labelStr(h.getLabels(), "le", h.boundLabel(i)))
                            .append(' ').append(cum[i]).append('\n');
                }
                double sum = h.sumMs();
                sb.append(name).append("_sum").append(labelStr(h.getLabels(), null, null))
                        .append(' ').append(fmt(sum)).append('\n');
                sb.append(name).append("_count").append(labelStr(h.getLabels(), null, null))
                        .append(' ').append(h.count()).append('\n');
            }
            sb.append('\n');
        }

        // Timer 按 Summary 导出：客户端算好的分位数
        Map<String, List<Timer>> timerGroups = groupByName(new ArrayList<Timer>(timers.values()));
        for (Map.Entry<String, List<Timer>> e : timerGroups.entrySet()) {
            String name = sanitizeName(e.getKey());
            help(sb, name, helps.get(e.getKey()), "summary");
            type(sb, name, "summary");
            for (Timer t : e.getValue()) {
                double[] qs = {0.5d, 0.9d, 0.99d};
                String[] qls = {"0.5", "0.9", "0.99"};
                for (int i = 0; i < qs.length; i++) {
                    // 单位统一成毫秒并写进名字：Prometheus 约定基本单位（秒），
                    // 这里保留毫秒是为了和页面上的数字对得上，名字里显式带 _ms 避免歧义。
                    sb.append(name).append("_ms").append(labelStr(t.getLabels(), "quantile", qls[i]))
                            .append(' ').append(fmt(t.percentile(qs[i]))).append('\n');
                }
                sb.append(name).append("_ms_max").append(labelStr(t.getLabels(), null, null))
                        .append(' ').append(fmt(t.maxMillis())).append('\n');
                sb.append(name).append("_ms_count").append(labelStr(t.getLabels(), null, null))
                        .append(' ').append(t.count()).append('\n');
                sb.append(name).append("_ms_sum").append(labelStr(t.getLabels(), null, null))
                        .append(' ').append(fmt(t.totalMillis())).append('\n');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    /** 生成 {@code name{k="v",k2="v2"}} 形式的唯一键 */
    public static String key(String name, Map<String, String> labels) {
        if (labels == null || labels.isEmpty()) {
            return name;
        }
        StringBuilder sb = new StringBuilder(name);
        sb.append('{');
        boolean first = true;
        for (Map.Entry<String, String> e : labels.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(e.getKey()).append("=\"").append(e.getValue()).append('"');
        }
        return sb.append('}').toString();
    }

    /** 用 k1,v1,k2,v2... 构造有序标签表，方便调用方少写 Map */
    public static Map<String, String> labels(String... kv) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        if (kv != null) {
            for (int i = 0; i + 1 < kv.length; i += 2) {
                m.put(kv[i], kv[i + 1]);
            }
        }
        return m;
    }

    /**
     * 把名字里的非法字符换成下划线。
     * Prometheus 允许 {@code [a-zA-Z0-9_:]}，所以 {@code http.request.duration} 这种
     * 点号命名必须转成 {@code http_request_duration}——这也是 Actuator 导出时
     * 会把 {@code .} 换成 {@code _} 的原因。
     */
    public static String sanitizeName(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "unnamed";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == ':';
            sb.append(ok ? c : '_');
        }
        if (sb.length() > 0 && sb.charAt(0) >= '0' && sb.charAt(0) <= '9') {
            sb.insert(0, '_');
        }
        return sb.toString();
    }

    /** 拼标签串；extraKey/extraValue 非空时追加一个额外标签（如 le、quantile） */
    private static String labelStr(Map<String, String> labels, String extraKey, String extraValue) {
        boolean hasExtra = extraKey != null && extraValue != null;
        if ((labels == null || labels.isEmpty()) && !hasExtra) {
            return "";
        }
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        if (labels != null) {
            for (Map.Entry<String, String> e : labels.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append(e.getKey()).append("=\"").append(escapeLabel(e.getValue())).append('"');
            }
        }
        if (hasExtra) {
            if (!first) {
                sb.append(',');
            }
            sb.append(extraKey).append("=\"").append(escapeLabel(extraValue)).append('"');
        }
        return sb.append('}').toString();
    }

    /**
     * 标签值转义：反斜杠、双引号、换行三个字符。
     * 不转义会让抓取端解析成错误的键值对——如果标签值来自用户输入（千万不要），
     * 这就成了注入点。
     */
    private static String escapeLabel(String v) {
        if (v == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(v.length() + 8);
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '\\') {
                sb.append("\\\\");
            } else if (c == '"') {
                sb.append("\\\"");
            } else if (c == '\n') {
                sb.append("\\n");
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static void help(StringBuilder sb, String name, String text, String type) {
        String h = (text == null || text.isEmpty()) ? (name + " (" + type + ")") : text;
        sb.append("# HELP ").append(name).append(' ').append(h.replace('\n', ' ')).append('\n');
    }

    private static void type(StringBuilder sb, String name, String type) {
        sb.append("# TYPE ").append(name).append(' ').append(type).append('\n');
    }

    /** 按 name 分组，保持 TreeMap 的字典序，输出稳定便于 diff */
    private static <M> Map<String, List<M>> groupByName(List<M> all) {
        Map<String, List<M>> grouped = new TreeMap<String, List<M>>();
        for (M m : all) {
            String n;
            if (m instanceof Counter) {
                n = ((Counter) m).getName();
            } else if (m instanceof Gauge) {
                n = ((Gauge) m).getName();
            } else if (m instanceof Timer) {
                n = ((Timer) m).getName();
            } else {
                n = ((Histogram) m).getName();
            }
            List<M> list = grouped.get(n);
            if (list == null) {
                list = new ArrayList<M>();
                grouped.put(n, list);
            }
            list.add(m);
        }
        return grouped;
    }

    private static double fmt(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return 0.0d;
        }
        return v;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0d) / 1000.0d;
    }
}
