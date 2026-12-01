package com.example.cloud.lab.ops.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 本实验台的可调参数（前缀 {@code integrated.ops}）。
 *
 * <p><b>为什么这些参数要外置、而不是写死在代码里</b>：三个环形缓冲区的大小直接决定
 * 这个服务的内存占用。生产上「采样率 / 缓冲区长度」是必须能调的：
 * 排查问题时希望留得多（比如 span 5000 条），日常运行希望占得少（500 条）。
 * 写死就意味着排查故障要先改代码再重新发布——故障现场早就没了。</p>
 *
 * <p>注意 {@code @ConfigurationProperties} 的宽松绑定：yml 里写
 * {@code metrics-ring-size} 或 {@code metricsRingSize} 都能绑到 {@code metricsRingSize} 上。</p>
 *
 * <p>坑：本类同时打了 {@code @Component}，所以不需要在启动类上再写
 * {@code @EnableConfigurationProperties}。如果只写 {@code @ConfigurationProperties}
 * 而不注册成 bean，启动后这些字段全是默认值，不会报错——这种「静默不生效」最难查。</p>
 */
@Component
@ConfigurationProperties(prefix = "integrated.ops")
public class OpsProperties {

    /** Timer 分位数环形数组长度：样本越多分位数越准，但占内存也越多（每样本 8 字节） */
    private int metricsRingSize = 512;

    /** 链路 span 环形缓冲条数：500 条足够看清最近几分钟的调用 */
    private int spanRingSize = 500;

    /** 结构化日志环形缓冲条数 */
    private int logRingSize = 500;

    /** 服务名，用于 /ops/state 与 Prometheus 的 job 标签说明 */
    private String serviceName = "lab-ops";

    /**
     * deploy 目录位置。留空表示自动探测（从 user.dir 往上找），
     * 因为「用 IDE 跑」和「用 java -jar 跑」的当前工作目录不是同一个。
     */
    private String deployDir = "";

    public int getMetricsRingSize() {
        return metricsRingSize;
    }

    public void setMetricsRingSize(int metricsRingSize) {
        this.metricsRingSize = metricsRingSize;
    }

    public int getSpanRingSize() {
        return spanRingSize;
    }

    public void setSpanRingSize(int spanRingSize) {
        this.spanRingSize = spanRingSize;
    }

    public int getLogRingSize() {
        return logRingSize;
    }

    public void setLogRingSize(int logRingSize) {
        this.logRingSize = logRingSize;
    }

    public String getServiceName() {
        return serviceName;
    }

    public void setServiceName(String serviceName) {
        this.serviceName = serviceName;
    }

    public String getDeployDir() {
        return deployDir;
    }

    public void setDeployDir(String deployDir) {
        this.deployDir = deployDir;
    }
}
