package com.example.cloud.lab.ops.health;

import org.springframework.stereotype.Component;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 磁盘健康探针：{@code File.getUsableSpace()} + 各挂载点使用率。
 *
 * <p><b>为什么磁盘必须单独做健康检查</b>：磁盘写满是最典型的「服务看起来活着、
 * 什么都不能干」的故障。表现是：HTTP 端口通、CPU 不高、日志还在打（打到最后一点空间），
 * 但所有需要写盘的请求全部失败——上传失败、数据库写失败、
 * 日志滚动失败（然后你就失去了排查手段，雪上加霜）。
 * 这个故障<b>慢、隐蔽、且往往在半夜发生</b>，必须靠探针提前拦住。</p>
 *
 * <p><b>阈值怎么定</b>：不能只看「有没有剩余空间」。要算「还能撑多久」更实用：
 * {@code 剩余空间 / 每小时增长量}。本实验给的是简单的绝对阈值（5% 告警、1% DOWN），
 * 因为这是教学环境；生产上必须结合日志增长速度算预计耗尽时间（time-to-full）。
 * 「磁盘 %」这个指标单独看会骗人：100GB 盘剩 5GB 看着还有 5%，
 * 但日志一小时写 2GB，两个半小时后就挂了。</p>
 *
 * <p><b>坑：{@code getUsableSpace()} 不等于 {@code getFreeSpace()}</b>。
 * 前者扣掉了给 root 的保留空间（ext4 默认 5%），是普通用户实际能用的量；
 * 后者是文件系统层面的空闲块。<b>对应用健康来说，能用多少才是关键</b>，
 * 所以这里用 usable。还有：{@code getTotalSpace()} 在容器里看到的是挂载卷而不是整块盘，
 * 别拿去算「这台机器还有多少盘」。</p>
 */
@Component
public class DiskHealthIndicator implements HealthIndicator {

    /** 使用率超过它算 DOWN */
    private static final double DOWN_RATIO = 0.99d;
    /** 使用率超过它算「还能用但要告警」，这里仍返回 UP，只把 warn 放进 details */
    private static final double WARN_RATIO = 0.95d;
    /** 绝对下限：不管比例多少，可用空间低于 50MB 就该 DOWN */
    private static final long MIN_USABLE_BYTES = 50L * 1024 * 1024;

    @Override
    public String name() {
        return "disk";
    }

    @Override
    public HealthResult check() {
        long start = System.currentTimeMillis();
        Map<String, Object> details = new LinkedHashMap<String, Object>();
        try {
            List<Map<String, Object>> mounts = new ArrayList<Map<String, Object>>();
            // 只探关键目录：工作目录（放 jar 和日志）与临时目录。
            // 不要遍历所有挂载点——容器里可能有几十个 volume，每个都 stat 一遍会让探针变慢。
            String[] targets = {
                    System.getProperty("user.dir", "."),
                    System.getProperty("java.io.tmpdir", "/tmp")
            };
            boolean anyDown = false;
            boolean anyWarn = false;
            long minUsable = Long.MAX_VALUE;
            for (String t : targets) {
                File f = new File(t);
                if (!f.exists()) {
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                long total = f.getTotalSpace();
                long usable = f.getUsableSpace();
                long free = f.getFreeSpace();
                double usedRatio = total <= 0 ? 0d : (total - usable) / (double) total;
                m.put("path", f.getAbsolutePath());
                m.put("totalBytes", total);
                m.put("usableBytes", usable);
                m.put("freeBytes", free);
                m.put("usedRatio", round4(usedRatio));
                m.put("thresholds", "warn=" + (int) (WARN_RATIO * 100) + "%, down="
                        + (int) (DOWN_RATIO * 100) + "%, minUsable=" + MIN_USABLE_BYTES);
                // 坑：这里必须和「绝对下限」MIN_USABLE_BYTES 比，不能和滚动中的 minUsable 比，
                // 否则第一次循环 minUsable 还是 Long.MAX_VALUE，任何磁盘都会被判成 DOWN。
                if (usable < MIN_USABLE_BYTES || usedRatio >= DOWN_RATIO) {
                    anyDown = true;
                    m.put("verdict", "DOWN");
                } else if (usedRatio >= WARN_RATIO) {
                    anyWarn = true;
                    m.put("verdict", "WARN");
                } else {
                    m.put("verdict", "OK");
                }
                if (usable < minUsable) {
                    minUsable = usable;
                }
                mounts.add(m);
            }
            long cost = System.currentTimeMillis() - start;
            details.put("mounts", mounts);
            // 把「所有挂载点里最紧张的那个剩余空间」单独拎出来，页面/告警截图一眼能看到
            details.put("minUsableBytes", minUsable == Long.MAX_VALUE ? -1L : minUsable);
            details.put("os", System.getProperty("os.name"));
            if (anyDown) {
                details.put("hint", "磁盘接近写满：日志、临时文件、容器镜像层都会受影响。"
                        + "先查 deploy/log-rotate.sh 是否在跑，再 du -sh 找大文件。");
                return HealthResult.down(name(), cost, details);
            }
            if (anyWarn) {
                details.put("hint", "磁盘使用率已超 " + (int) (WARN_RATIO * 100)
                        + "%，尚可用。建议按「剩余空间 / 每小时增长」估算耗尽时间。");
            }
            return HealthResult.up(name(), cost, details);
        } catch (Exception e) {
            long cost = System.currentTimeMillis() - start;
            details.put("error", e.getClass().getSimpleName());
            details.put("message", String.valueOf(e.getMessage()));
            // 读不到磁盘信息属于「信息缺失」而不是「磁盘坏了」，所以是 UNKNOWN
            return HealthResult.unknown(name(), cost, details);
        }
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0d) / 10000.0d;
    }

    /** 给 /ops/health 的 meta 用：把阈值暴露出去，页面能解释「为什么是 DOWN」 */
    public Map<String, Object> thresholds() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("downRatio", DOWN_RATIO);
        m.put("warnRatio", WARN_RATIO);
        m.put("minUsableBytes", MIN_USABLE_BYTES);
        return m;
    }
}
