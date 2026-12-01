package com.example.cloud.lab.ops.runtime;

import com.example.cloud.lab.ops.config.OpsProperties;
import com.example.cloud.platform.common.api.ApiResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * JVM 与运行时自查接口。
 *
 * <p>把 {@link RuntimeLab} 的数据暴露成 HTTP，等价于一组「自己实现的 actuator」。
 * 这四个接口对应生产排障的四种典型动作：</p>
 * <ul>
 *   <li>{@code /ops/runtime} —— 一屏看全（什么都不知道时先打这个）；</li>
 *   <li>{@code /ops/runtime/memory} —— 内存/GC 有嫌疑时看这个；</li>
 *   <li>{@code /ops/runtime/threads} —— 想一眼看出线程数、状态分布、有没有死锁；</li>
 *   <li>{@code /ops/runtime/thread-dump} —— 要交现场给同事时，把整份栈带走。</li>
 * </ul>
 *
 * <p><b>安全提示（真上线必须做）</b>：线程 dump 里会带出类名、SQL、URL、
 * 有时还有 token 片段，{@code /ops/**} 在生产<b>绝不能公网可达</b>，
 * 至少要网关鉴权 + 内网段限制。本实验为了教学把它放在 {@code /ops} 下，
 * 由网关统一转发，真实项目应再叠一层管理端口（spring-boot 的 management.server.port）
 * 或直接把 {@code /ops} 只绑定到 127.0.0.1。</p>
 */
@RestController
@RequestMapping("/ops/runtime")
public class RuntimeController {

    private final RuntimeLab lab;
    private final OpsProperties props;

    public RuntimeController(RuntimeLab lab, OpsProperties props) {
        this.lab = lab;
        this.props = props;
    }

    /** 一屏看全：memory + threads 摘要 + cpu + bootArgs */
    @GetMapping
    public ApiResult<Map<String, Object>> overview() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("service", props.getServiceName());
        out.put("bootArgs", lab.bootArgs());
        out.put("cpu", lab.cpu());

        Map<String, Object> mem = lab.memory();
        // 全量 memoryPools 有 5~9 项，总览里只留堆和非堆，细节去 /memory
        out.put("memory", mem);

        Map<String, Object> th = lab.threads();
        Map<String, Object> thBrief = new LinkedHashMap<String, Object>();
        thBrief.put("threadCount", th.get("threadCount"));
        thBrief.put("peakThreadCount", th.get("peakThreadCount"));
        thBrief.put("daemonThreadCount", th.get("daemonThreadCount"));
        thBrief.put("byState", th.get("byState"));
        thBrief.put("deadlockedCount", th.get("deadlockedCount"));
        thBrief.put("deadlocks", th.get("deadlocks"));
        out.put("threads", thBrief);

        out.put("mbeanCount", mbeanCount());
        out.put("note", "这一屏等价于 jstat + jstack + jinfo 的摘要。"
                + "线上拿不到 shell 时，它就是你的唯一现场。");
        return ApiResult.ok(out).withService(props.getServiceName());
    }

    @GetMapping("/memory")
    public ApiResult<Map<String, Object>> memory() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("service", props.getServiceName());
        out.putAll(lab.memory());
        return ApiResult.ok(out).withService(props.getServiceName());
    }

    @GetMapping("/threads")
    public ApiResult<Map<String, Object>> threads() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("service", props.getServiceName());
        // 附带线程总数排行，方便看「哪个池线程最多」
        out.putAll(lab.threads());
        return ApiResult.ok(out).withService(props.getServiceName());
    }

    /**
     * 线程栈。
     *
     * <p>{@code maxThreads} 默认 50、{@code maxFrames} 默认 15。
     * 故意做成可调：排障时通常先默认值扫一眼，发现可疑线程名后
     * 再 {@code ?maxThreads=200&maxFrames=80} 拿全量。
     * <b>不要无脑拿全量</b>：200 线程 × 80 帧的文本能到 1MB+，
     * 在浏览器里渲染会把页面卡死，而且你已经不看了。</p>
     */
    @GetMapping("/thread-dump")
    public ApiResult<Map<String, Object>> threadDump(
            @RequestParam(value = "maxThreads", defaultValue = "50") int maxThreads,
            @RequestParam(value = "maxFrames", defaultValue = "15") int maxFrames) {
        Map<String, Object> out = lab.threadDump(Math.min(maxThreads, 400), Math.min(maxFrames, 200));
        out.put("service", props.getServiceName());
        return ApiResult.ok(out).withService(props.getServiceName());
    }

    /** 已注册的 MBean 名字（前 60 个）：演示「JMX 里到底有什么」 */
    @GetMapping("/mbeans")
    public ApiResult<Map<String, Object>> mbeans() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        int total = 0;
        Set<String> names = new TreeSet<String>();
        try {
            MBeanServer server = ManagementFactory.getPlatformMBeanServer();
            Set<ObjectName> all = server.queryNames(null, null);
            total = all.size();
            int n = 0;
            for (ObjectName on : all) {
                if (n++ >= 60) {
                    names.add("... 其余 " + (total - 60) + " 个已省略");
                    break;
                }
                names.add(on.getCanonicalName());
            }
        } catch (Exception e) {
            out.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        out.put("total", total);
        out.put("names", names);
        out.put("explain", "ThreadMXBean / MemoryMXBean / GarbageCollectorMXBean 本质上都是 MBean，"
                + "jconsole、jvisualvm、Prometheus 的 jmx_exporter 读的都是这一套注册表。"
                + "理解 MBean 就理解了「所有监控工具为什么能统一读数」。");
        return ApiResult.ok(out).withService(props.getServiceName());
    }

    private int mbeanCount() {
        try {
            return ManagementFactory.getPlatformMBeanServer().queryNames(null, null).size();
        } catch (Exception e) {
            return -1;
        }
    }
}
