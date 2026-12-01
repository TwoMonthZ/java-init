package com.example.cloud.lab.netty.service;

import com.example.cloud.lab.netty.config.NettyProperties;
import com.example.cloud.lab.netty.core.NettyServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 管理两个 Netty TCP 服务的生命周期，并作为查询入口。
 *
 * <p><b>为什么在 {@code ApplicationReadyEvent} 里启动而不是 {@code @PostConstruct}</b>：
 * {@code @PostConstruct} 阶段 Spring 容器还没完全就绪（Web 端口没监听、Nacos 没注册），
 * 此时开一个"对外服务"会让监控在服务自己还没准备好时就探到它。
 * 用 {@code ApplicationReadyEvent} 表示"应用已经能对外提供服务了"，语义更准确。</p>
 *
 * <p><b>启动失败为什么不阻断整个应用</b>：两个 TCP 端口（9098/9099）属于教学资源，
 * 如果它们被别的进程占用，让 HTTP 8085 也起不来是过度惩罚——页面还能打开、
 * 还能看到"某个 server 没起来"的明确提示。所以这里 catch 住异常，只记日志，
 * 由 {@link #isRunning()} 反映到 {@code /netty/state} 里，页面上会显示红色徽标。</p>
 */
@Service
public class NettyServerRegistry implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(NettyServerRegistry.class);

    private final NettyProperties props;
    private final NettyServer blocking;
    private final NettyServer offloaded;

    public NettyServerRegistry(NettyProperties props) {
        this.props = props;
        // 注意顺序：先把两个 server 实例 new 出来（此时还没 bind 端口），
        // 这样即使 start 失败，查询接口仍能返回"端口/线程模型"等静态信息。
        this.blocking = new NettyServer("blocking", props.getBlockingPort(), props, false);
        this.offloaded = new NettyServer("offloaded", props.getOffloadedPort(), props, true);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void startServers() {
        startOne(blocking);
        startOne(offloaded);
    }

    private void startOne(NettyServer server) {
        try {
            server.start();
        } catch (InterruptedException e) {
            // 恢复中断标记：启动过程被中断，说明应用正在关闭
            Thread.currentThread().interrupt();
            log.error("[{}] 启动被中断（应用可能正在关闭）", server.getName());
        } catch (Exception e) {
            log.error("[{}] 启动失败：port={}，原因={}。"
                            + "页面仍可访问，/netty/state 里该 server 的 running=false。"
                            + "常见原因：端口被别的进程占用（用 netstat -ano | findstr :{} 查看）。",
                    server.getName(), Integer.valueOf(server.getPort()), e.toString(),
                    Integer.valueOf(server.getPort()));
        }
    }

    /** 按名字取（blocking / offloaded），未知名字返回 null。 */
    public NettyServer byName(String name) {
        if (name == null) {
            return null;
        }
        if ("blocking".equalsIgnoreCase(name.trim())) {
            return blocking;
        }
        if ("offloaded".equalsIgnoreCase(name.trim())) {
            return offloaded;
        }
        return null;
    }

    public List<NettyServer> all() {
        List<NettyServer> list = new ArrayList<NettyServer>(2);
        list.add(blocking);
        list.add(offloaded);
        return list;
    }

    /** 给 /netty/state 与 /netty/metrics 用的序列化视图。 */
    public List<Map<String, Object>> serverViews() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>(2);
        // blocking 在前、offloaded 在后，页面上按这个顺序并排展示
        list.add(view(blocking));
        list.add(view(offloaded));
        return list;
    }

    private Map<String, Object> view(NettyServer s) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", s.getName());
        m.put("port", Integer.valueOf(s.getPort()));
        m.put("threadModel", s.isOffloaded()
                ? "业务在独立线程池执行（" + props.getBusinessThreads() + " 线程）"
                : "业务在 EventLoop 线程执行");
        m.put("running", Boolean.valueOf(s.isRunning()));
        m.put("connections", Integer.valueOf(s.getStats().getConnections()));
        m.put("peakConnections", Integer.valueOf(s.getStats().getPeakConnections()));
        m.put("commands", Long.valueOf(s.getStats().getCommands()));
        m.put("bytesIn", Long.valueOf(s.getStats().getBytesIn()));
        m.put("bytesOut", Long.valueOf(s.getStats().getBytesOut()));
        return m;
    }

    public int getBusinessThreads() {
        return props.getBusinessThreads();
    }

    public int getIdleSeconds() {
        return props.getIdleSeconds();
    }

    public int getMaxFrameLength() {
        return props.getMaxFrameLength();
    }

    public int getProbeTimeoutMs() {
        return props.getProbeTimeoutMs();
    }

    public int getMaxSlowMillis() {
        return props.getMaxSlowMillis();
    }

    public int getLabMaxConcurrency() {
        return props.getLabMaxConcurrency();
    }

    public int getWorkerThreads() {
        return props.getWorkerThreads();
    }

    @Override
    public void destroy() {
        // 关闭顺序无所谓，两个 server 相互独立。各自负责优雅停掉自己的线程组。
        for (NettyServer s : all()) {
            try {
                if (s.isRunning()) {
                    s.stop();
                }
            } catch (RuntimeException e) {
                log.warn("[{}] 停止时出错（忽略）：{}", s.getName(), e.toString());
            }
        }
    }
}
