package com.example.cloud.lab.ops.runtime;

import org.springframework.stereotype.Component;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.OperatingSystemMXBean;
import java.lang.management.RuntimeMXBean;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * JVM 与运行时自查：<b>把 {@code jstat} / {@code jstack} / {@code jinfo} 干的事，用进程内 API 再做一遍</b>。
 *
 * <p>这个类存在的理由很简单：<b>线上出问题时，你往往没有 shell</b>。
 * 容器里没有 jdk 工具（只有 JRE）、没有权限 exec、或者压根是个不想开 SSH 的环境。
 * 这时候如果应用自己暴露了 {@code /ops/runtime/thread-dump}，
 * 就能直接从浏览器拿到线程栈——<b>能拿到现场，问题就解决了一半</b>。</p>
 *
 * <h3>jstack 能做的事，ThreadMXBean 也能做</h3>
 * <p>{@code jstack <pid>} 本质就是通过 attach 机制让目标 JVM 调 {@code ThreadMXBean.dumpAllThreads()}。
 * 本类的 {@link #threadDump()} 是同一份数据（同一个 {@code ThreadInfo} 对象），
 * 区别只是打印格式。所以<b>不要再迷信「必须 jstack」</b>——
 * {@code /actuator/threaddump} 早就是标准做法了。</p>
 *
 * <h3>怎么看线程栈（这是排查 CPU 100% 与「卡住」的第一手材料）</h3>
 * <ol>
 *   <li><b>大量线程停在同一个方法</b> → 那个方法有问题（慢 SQL、无超时的 HTTP 调用、
 *       对同一个锁的争抢）。找「同一个栈帧出现几十次」的那个。</li>
 *   <li><b>RUNNABLE 但一直在同一个位置</b> → 真在烧 CPU（死循环、正则回溯爆炸、
 *       序列化大对象）。注意：<b>RUNNABLE 不等于占 CPU</b>——等 socket 读的线程
 *       在某些平台上也是 RUNNABLE。所以光看状态不够，要「隔几秒采样两次、
 *       看栈顶是不是同一个方法」，这才是 CPU 100% 的正确判据（也是 async-profiler 的原理）。</li>
 *   <li><b>BLOCKED</b> → 在等 {@code synchronized} 锁。栈里会直接写出
 *       {@code - waiting to lock <0x...> (a xxx.class)} 和锁的持有者线程，
 *       <b>这是 JDK 白送的答案</b>，别自己去猜。</li>
 *   <li><b>WAITING / TIMED_WAITING</b> → 在等别人。要看清等的是
 *       {@code ThreadPoolExecutor.getTask}（池空转、正常）、
 *       {@code CountDownLatch.await}（业务在等）、
 *       还是 {@code Object.wait}（老代码在等通知）。前两种通常无害，第三种要细看。</li>
 *   <li><b>线程数持续增长</b> → 泄漏。典型原因：自己 new ThreadPoolExecutor 却没复用、
 *       HTTP 客户端没超时导致线程堆积、熔断器没生效。</li>
 * </ol>
 *
 * <h3>死锁的四个必要条件（面试常问，也解释了为什么不能只查一个）</h3>
 * <p><b>互斥、持有并等待、不可剥夺、循环等待</b>——四个同时成立才死锁，破坏任一个就不会死。
 * {@code ThreadMXBean.findDeadlockedThreads()} 找的是<b>「循环等待」这一个条件</b>
 * 形成的环，所以它：
 * <ul>
 *   <li>能精确找到 {@code synchronized} / {@code ReentrantLock} 的经典死锁；</li>
 *   <li><b>找不到</b> {@code ReentrantLock.tryLock(0)} 失败后不重试、
 *       或者两个线程互相 {@code future.get()} 导致的「活锁/饿死」——
 *       那些不是环，是逻辑问题。<b>找不到不等于没死锁</b>，这是这个 API 最大的坑。</li>
 * </ul></p>
 */
@Component
public class RuntimeLab {

    private final long startMs = System.currentTimeMillis();

    /**
     * 堆内存 + GC 统计。
     *
     * <p>{@code Runtime.maxMemory()} 就是 {@code -Xmx}（堆上限）。
     * 很多人以为 {@code -Xmx} 是「进程能用多少内存」，其实<b>只是堆</b>——
     * 进程实际 RSS = 堆 + 元空间 + 线程栈（每线程约 1MB）+ 直接内存（NIO/DirectByteBuffer）
     * + CodeCache + GC 自身结构。这就是 `docker stats` 显示的内存比 `-Xmx` 大几百 MB 的原因。
     * 如果按 `-Xmx512m` 去设容器的 `memory limit` 为 512m，容器会被 OOMKilled——
     * <b>这是容器化 Java 最常见的坑</b>。</p>
     *
     * <p>关于 {@code used/committed/max} 三者：
     * <b>used</b> 是真正放了对象的内存；<b>committed</b> 是已经向 OS 要到的内存（可以向 OS 还）；
     * <b>max</b> 是上限。GC 之后 used 会掉、committed 通常不掉（JVM 不爱还内存），
     * 所以「committed 一直涨」是正常的，「used 一直涨且 GC 后不降」才是泄漏。</p>
     */
    public Map<String, Object> memory() {
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        MemoryUsage heap = mem.getHeapMemoryUsage();
        MemoryUsage nonHeap = mem.getNonHeapMemoryUsage();
        Runtime rt = Runtime.getRuntime();

        Map<String, Object> heapMap = usage(heap);
        heapMap.put("utilization", heap.getMax() > 0
                ? round4(heap.getUsed() / (double) heap.getMax()) : 0.0d);
        heapMap.put("xmxBytes", rt.maxMemory());
        heapMap.put("freeBytes", rt.freeMemory());
        heapMap.put("totalBytes", rt.totalMemory());

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("heap", heapMap);
        out.put("nonHeap", usage(nonHeap));
        out.put("gc", gcStats());
        out.put("memoryPools", poolStats());
        out.put("explain", "max 就是 -Xmx（仅堆）。进程真实内存 = 堆 + 元空间 + 线程栈 + 直接内存 + CodeCache，"
                + "所以容器的 memory limit 必须比 -Xmx 大 30%~50%，否则会被 OOMKilled。");
        return out;
    }

    /** 线程总数 + 按状态分组 + 死锁检测 */
    public Map<String, Object> threads() {
        ThreadMXBean tmx = ManagementFactory.getThreadMXBean();
        ThreadInfo[] infos = tmx.dumpAllThreads(false, false);

        // 按状态分组：TreeMap 保证输出顺序稳定，便于 diff
        Map<String, Integer> byState = new TreeMap<String, Integer>();
        // 按线程名前缀分组：这是发现「线程泄漏」最有效的方式
        // （看到 "pool-12-thread-3" 这种序号很大的名字，就知道有人在反复创建线程池）
        Map<String, Integer> byPrefix = new TreeMap<String, Integer>();

        for (ThreadInfo ti : infos) {
            String st = ti == null || ti.getThreadState() == null
                    ? "UNKNOWN" : ti.getThreadState().name();
            Integer c = byState.get(st);
            byState.put(st, c == null ? 1 : c + 1);

            String p = prefix(ti == null ? "?" : ti.getThreadName());
            Integer pc = byPrefix.get(p);
            byPrefix.put(p, pc == null ? 1 : pc + 1);
        }

        List<Map<String, Object>> deadlocks = new ArrayList<Map<String, Object>>();
        long[] deadlocked = tmx.findDeadlockedThreads();
        if (deadlocked != null && deadlocked.length > 0) {
            // findDeadlockedThreads 只查 ReentrantLock / synchronized 的循环等待，
            // 查不到互相 future.get() 那种逻辑死锁——见类注释「找不到不等于没死锁」
            ThreadInfo[] dl = tmx.getThreadInfo(deadlocked, true, true);
            if (dl != null) {
                for (ThreadInfo ti : dl) {
                    if (ti == null) {
                        continue;
                    }
                    Map<String, Object> m = new LinkedHashMap<String, Object>();
                    m.put("threadId", ti.getThreadId());
                    m.put("threadName", ti.getThreadName());
                    m.put("state", String.valueOf(ti.getThreadState()));
                    m.put("lockName", ti.getLockName());
                    m.put("lockOwnerName", ti.getLockOwnerName());
                    LockInfo lock = ti.getLockInfo();
                    if (lock != null) {
                        m.put("lockClass", lock.getClassName());
                        m.put("lockIdentityHash", lock.getIdentityHashCode());
                    }
                    // 栈只取前 10 帧：页面展示用，全量去 /thread-dump
                    List<String> stack = new ArrayList<String>();
                    StackTraceElement[] stes = ti.getStackTrace();
                    for (int i = 0; i < stes.length && i < 10; i++) {
                        stack.add(stes[i].toString());
                    }
                    m.put("stack", stack);
                    deadlocks.add(m);
                }
            }
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("threadCount", infos.length);
        out.put("peakThreadCount", tmx.getPeakThreadCount());
        out.put("daemonThreadCount", tmx.getDaemonThreadCount());
        out.put("totalStartedThreadCount", tmx.getTotalStartedThreadCount());
        out.put("byState", byState);
        out.put("byNamePrefix", limitMap(byPrefix, 20));
        out.put("deadlocks", deadlocks);
        out.put("deadlockedCount", deadlocks.size());
        out.put("threadCountCpu", tmx.isThreadCpuTimeSupported() ? "supported" : "unsupported");
        out.put("explain", "看线程数增长找泄漏；看 BLOCKED 找锁竞争；看 RUNNABLE 是否卡在同一个方法找 CPU 100%。"
                + "findDeadlockedThreads 只找「循环等待」形成的环，找不到不等于没死锁。");
        return out;
    }

    /**
     * 文本版线程栈：前 {@code maxThreads} 个线程，每个前 {@code maxFrames} 帧。
     *
     * <p><b>为什么要限制条数</b>：一个 Spring Boot 应用常态 60+ 线程，
     * 加连接池、GC 线程、Nacos 的 gRPC 线程能到 200+。
     * 全量 dump 有 1~2MB，浏览器加载会卡，而且<b>真正重要的几个线程会被淹没</b>。
     * 生产排障的做法也是这样：先看总量和状态分布，再定向看可疑线程。</p>
     *
     * <p><b>格式刻意模仿 jstack</b>，这样熟悉 jstack 的人一眼能读，
     * 也能直接丢进 fastthread.io 这类在线分析器（它们认这个格式）。</p>
     */
    public Map<String, Object> threadDump(int maxThreads, int maxFrames) {
        ThreadMXBean tmx = ManagementFactory.getThreadMXBean();
        int mt = maxThreads <= 0 ? 50 : maxThreads;
        int mf = maxFrames <= 0 ? 15 : maxFrames;
        ThreadInfo[] infos = tmx.dumpAllThreads(
                tmx.isObjectMonitorUsageSupported(), tmx.isSynchronizerUsageSupported());

        // 坑：jstack 的输出里有 daemon/prio，但 ThreadInfo 里**没有**这两个字段
        // （ThreadInfo 只描述「被 dump 的那一瞬」，不含 Thread 对象的属性）。
        // 想拿到 daemon/priority 必须回头看活着的 Thread 对象，所以这里建一份 id → Thread 的索引。
        Map<Long, Thread> alive = new LinkedHashMap<Long, Thread>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            alive.put(t.getId(), t);
        }

        StringBuilder sb = new StringBuilder(16384);
        sb.append("Full thread dump (ThreadMXBean) at ")
                .append(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(new java.util.Date()))
                .append('\n');
        sb.append("threads total=").append(infos.length)
                .append(", showing first ").append(Math.min(mt, infos.length))
                .append(", frames per thread=").append(mf).append('\n');
        sb.append("提示：找同一个栈顶出现多次的方法 = CPU 热点；找 BLOCKED + waiting to lock = 锁竞争\n\n");

        int shown = 0;
        int printed = 0;
        for (ThreadInfo ti : infos) {
            if (ti == null) {
                continue;
            }
            if (printed >= mt) {
                sb.append("... 其余 ").append(infos.length - printed).append(" 个线程已省略\n");
                break;
            }
            printed++;
            appendThread(sb, ti, mf, alive.get(ti.getThreadId()));
            shown++;
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("dump", sb.toString());
        out.put("threadCount", infos.length);
        out.put("shownThreads", shown);
        out.put("maxFrames", mf);
        out.put("bytes", sb.length());
        out.put("explain", "这是 jstack 的等价物：ThreadMXBean.dumpAllThreads() 与 jstack 读的是同一份数据。"
                + "线上没有 shell 时，这个接口就是唯一能拿到现场的手段。");
        return out;
    }

    /** 按 jstack 的格式打印一个线程（daemon/prio 从活 Thread 对象取，ThreadInfo 里没有） */
    private static void appendThread(StringBuilder sb, ThreadInfo ti, int maxFrames, Thread live) {
        sb.append('"').append(ti.getThreadName()).append('"')
                .append(" #").append(ti.getThreadId())
                .append(live != null && live.isDaemon() ? " daemon" : "")
                .append(" prio=").append(live != null ? live.getPriority() : "?")
                .append(" state=").append(ti.getThreadState());
        if (ti.getLockName() != null) {
            sb.append(" on ").append(ti.getLockName());
        }
        if (ti.getLockOwnerName() != null) {
            sb.append(" owned by \"").append(ti.getLockOwnerName())
                    .append("\" #").append(ti.getLockOwnerId());
        }
        sb.append('\n');
        if (ti.getLockInfo() != null) {
            sb.append("    - waiting to lock ").append(ti.getLockInfo()).append('\n');
        }
        StackTraceElement[] stes = ti.getStackTrace();
        for (int i = 0; i < stes.length && i < maxFrames; i++) {
            sb.append("    at ").append(stes[i].toString()).append('\n');
        }
        if (stes.length > maxFrames) {
            sb.append("    ... ").append(stes.length - maxFrames).append(" more\n");
        }
        LockInfo[] synchronizers = ti.getLockedSynchronizers();
        if (synchronizers != null && synchronizers.length > 0) {
            sb.append("    Locked synchronizers:\n");
            for (LockInfo li : synchronizers) {
                sb.append("    - ").append(li).append('\n');
            }
        }
        sb.append('\n');
    }

    /** CPU / 系统负载 / 核数 */
    public Map<String, Object> cpu() {
        OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
        Runtime rt = Runtime.getRuntime();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("os", os.getName());
        out.put("osVersion", os.getVersion());
        out.put("arch", os.getArch());
        out.put("availableProcessors", os.getAvailableProcessors());
        out.put("systemLoadAverage", round4(os.getSystemLoadAverage()));
        out.put("processCpuCount", rt.availableProcessors());

        // load average 的意思：过去 1 分钟可运行 + 不可中断的线程平均数。
        // 判据不是「>多少算高」，而是「和核数比」：8 核机器 load=8 才算满载，load=16 就是排队了。
        double load = os.getSystemLoadAverage();
        int cores = os.getAvailableProcessors();
        String verdict;
        if (load < 0) {
            verdict = "该平台不提供 load average（Windows 常见返回 -1），请用任务管理器或 typeperf";
        } else if (cores > 0 && load / cores < 0.7d) {
            verdict = "轻载";
        } else if (cores > 0 && load / cores < 1.0d) {
            verdict = "接近满载（load/cores < 1）";
        } else {
            verdict = "过载（load 已超过核数，请求在排队）";
        }
        out.put("loadPerCore", cores > 0 ? round4(load / cores) : 0.0d);
        out.put("verdict", verdict);

        // com.sun.management 的进程级 CPU 只能反射取，避免编译期依赖 JDK 内部 API
        out.put("processCpuLoad", reflectDouble(os, "getProcessCpuLoad"));
        out.put("systemCpuLoad", reflectDouble(os, "getSystemCpuLoad"));
        out.put("explain", "load average 只在 Linux/macOS 有意义，Windows 上 getSystemLoadAverage() 返回 -1；"
                + "判据是 load/核数，不是绝对值。");
        return out;
    }

    /**
     * 启动参数与 JVM 信息。
     *
     * <p><b>为什么要把启动参数暴露出来</b>：线上最常见的一类「配置没生效」投诉，
     * 根本不是配置问题，而是<b>启动命令里的 -Xmx、-D 参数和你以为的不一样</b>。
     * 比如 Dockerfile 里写死 {@code -Xmx256m}、然后 K8s 里又用 JAVA_OPTS 想改成 1g，
     * 结果后者被忽略（谁在后谁生效）。把 {@code ManagementFactory.getRuntimeMXBean()
     * .getInputArguments()} 暴露出来，一眼就能看到真相。</p>
     */
    public Map<String, Object> bootArgs() {
        RuntimeMXBean rt = ManagementFactory.getRuntimeMXBean();
        Runtime runtime = Runtime.getRuntime();
        long xmx = runtime.maxMemory();

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("pid", pid());
        out.put("jvmName", rt.getVmName());
        out.put("jvmVendor", rt.getVmVendor());
        out.put("jvmVersion", rt.getVmVersion());
        out.put("specVersion", rt.getSpecVersion());
        out.put("javaVersion", System.getProperty("java.version"));
        out.put("javaHome", System.getProperty("java.home"));
        out.put("classPathEntries", rt.getClassPath() == null ? 0
                : rt.getClassPath().split(java.io.File.pathSeparator).length);
        out.put("inputArguments", rt.getInputArguments());
        out.put("xmxBytes", xmx);
        out.put("xmxMb", Math.round(xmx / 1024.0d / 1024.0d));
        out.put("xmsBytes", runtime.totalMemory());
        out.put("startTimeMs", rt.getStartTime());
        out.put("uptimeMs", rt.getUptime());
        out.put("startedAt", new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
                .format(new java.util.Date(rt.getStartTime())));
        out.put("labUptimeMs", System.currentTimeMillis() - startMs);
        out.put("workingDir", System.getProperty("user.dir"));
        out.put("activeProfiles", System.getProperty("spring.profiles.active", "(未设置)"));
        out.put("timezone", java.util.TimeZone.getDefault().getID());
        out.put("fileEncoding", System.getProperty("file.encoding"));
        out.put("osName", System.getProperty("os.name"));
        out.put("xmxHint", "-Xmx 只是堆上限。「10 个可运行服务 × 256m」是这台 16GB 机器的合理分配："
                + "每个进程常驻约 180~240MB（堆 256m 上限 + 元空间 + 线程栈 + 直接内存），"
                + "10 个全起实测约 2.1GB（加 Nacos 约 2.5GB），留出 OS/MySQL/Redis/IDE 的余量。");
        out.put("inputArgsHint", "getInputArguments() 是 JVM 启动时真正生效的参数。"
                + "排查「-Xmx 没生效」时先看这里，而不是看 Dockerfile——"
                + "命令行里后出现的参数会覆盖前面的，环境变量 JAVA_OPTS 也常常被写死。");
        return out;
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private Map<String, Object> gcStats() {
        List<Map<String, Object>> gcs = new ArrayList<Map<String, Object>>();
        long totalCount = 0L;
        long totalTime = 0L;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("name", gc.getName());
            m.put("count", gc.getCollectionCount());
            m.put("timeMs", gc.getCollectionTime());
            // 平均停顿时间：GC 调优的核心指标。单次停顿 > 1s 就要关注了（STW 期间所有请求卡住）
            long c = gc.getCollectionCount();
            long t = gc.getCollectionTime();
            m.put("avgPauseMs", c > 0 ? round4(t / (double) c) : 0.0d);
            m.put("pools", gc.getMemoryPoolNames());
            gcs.add(m);
            if (c > 0) {
                totalCount += c;
            }
            if (t > 0) {
                totalTime += t;
            }
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("collectors", gcs);
        out.put("totalCount", totalCount);
        out.put("totalTimeMs", totalTime);
        out.put("avgPauseMs", totalCount > 0 ? round4(totalTime / (double) totalCount) : 0.0d);
        long up = ManagementFactory.getRuntimeMXBean().getUptime();
        out.put("gcTimeRatio", up > 0 ? round4(totalTime / (double) up) : 0.0d);
        out.put("explain", "avgPauseMs 是 GC 平均停顿；gcTimeRatio 是「一生中花在 GC 上的时间占比」。"
                + "后者超过 5% 说明内存压力大（GC 太频繁），再高就是「GC 抖动」，吞吐会崩。");
        return out;
    }

    private List<Map<String, Object>> poolStats() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("name", pool.getName());
            m.put("type", pool.getType() == null ? "?" : pool.getType().name());
            MemoryUsage u = pool.getUsage();
            if (u != null) {
                m.put("usedBytes", u.getUsed());
                m.put("committedBytes", u.getCommitted());
                m.put("maxBytes", u.getMax());
            }
            out.add(m);
        }
        return out;
    }

    private static Map<String, Object> usage(MemoryUsage u) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("usedBytes", u.getUsed());
        m.put("committedBytes", u.getCommitted());
        m.put("maxBytes", u.getMax());
        m.put("initBytes", u.getInit());
        m.put("usedMb", round4(u.getUsed() / 1024.0d / 1024.0d));
        m.put("committedMb", round4(u.getCommitted() / 1024.0d / 1024.0d));
        m.put("maxMb", round4(u.getMax() / 1024.0d / 1024.0d));
        return m;
    }

    /** 取线程名前缀：{@code http-nio-8189-exec-3} → {@code http-nio-8189-exec} */
    private static String prefix(String name) {
        if (name == null) {
            return "?";
        }
        int idx = name.lastIndexOf('-');
        while (idx > 0) {
            String tail = name.substring(idx + 1);
            if (isDigits(tail)) {
                return name.substring(0, idx);
            }
            idx = name.lastIndexOf('-', idx - 1);
        }
        return name;
    }

    private static boolean isDigits(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < '0' || s.charAt(i) > '9') {
                return false;
            }
        }
        return true;
    }

    /** 只保留前 N 项（按数量倒序），避免 byNamePrefix 输出过长 */
    private static Map<String, Object> limitMap(Map<String, Integer> in, int limit) {
        List<Map.Entry<String, Integer>> entries = new ArrayList<Map.Entry<String, Integer>>(in.entrySet());
        java.util.Collections.sort(entries, (a, b) -> b.getValue() - a.getValue());
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        int n = 0;
        for (Map.Entry<String, Integer> e : entries) {
            if (n++ >= limit) {
                out.put("...", entries.size() - limit);
                break;
            }
            out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    /** 反射取 com.sun.management 的方法；取不到返回 -1（OpenJ9 / 其他 JVM 没有） */
    private static double reflectDouble(Object target, String method) {
        try {
            java.lang.reflect.Method m = target.getClass().getMethod(method);
            Object v = m.invoke(target);
            if (v instanceof Double) {
                double d = (Double) v;
                return d < 0 ? -1.0d : round4(d);
            }
            return -1.0d;
        } catch (Exception e) {
            // 刻意吞掉：这是「锦上添花」的可指标，取不到不能影响主流程
            return -1.0d;
        }
    }

    /** 当前进程 pid。Java 8 没有 ProcessHandle，只能从 RuntimeMXBean 名字里切（格式 "pid@hostname"） */
    private static String pid() {
        String n = ManagementFactory.getRuntimeMXBean().getName();
        int at = n.indexOf('@');
        return at > 0 ? n.substring(0, at) : n;
    }

    private static double round4(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return 0.0d;
        }
        return Math.round(v * 10000.0d) / 10000.0d;
    }
}
