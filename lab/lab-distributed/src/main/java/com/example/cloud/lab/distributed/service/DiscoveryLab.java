package com.example.cloud.lab.distributed.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.stereotype.Service;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 实验 5：服务注册与发现（Nacos）。
 *
 * <pre>
 * 本类要证明的现象：
 *   为什么把写死的 http://192.168.1.7:8186 换成 lb://lab-distributed，系统就能扛住实例上下线。
 *   本实验直接读注册中心的本地视图，把「注册中心到底给了什么」摊开给你看。
 *
 * 一、注册中心的本质：一张「服务名 → 实例列表」的分布式缓存。
 *   它没有魔法，就是一张会变动的表：服务启动时写一行（注册），定时写心跳（续约），
 *   进程没了就不再写（过期摘除）。客户端拿到的是这张表的<b>一份本地副本</b>，
 *   负载均衡、重试、路由全都基于这份副本来做。
 *   想通这件事，你就不会再问「注册中心能不能存业务配置」——能，但那是滥用。
 *
 * 二、心跳与摘除的时序（Nacos 临时实例的默认值）。
 *   · 每 15 秒一次心跳：实例活着就持续续约。
 *   · 30 秒收不到心跳 → 标记为不健康（healthy=false），但<b>还留在列表里</b>。
 *   · 60 秒收不到心跳 → 从列表里摘除。
 *   为什么不健康了还留着：留一个「知道它坏了」的实例，比让流量去猜要强；
 *   而且短暂的网络抖动不该立刻把实例踢掉（那会引发大规模重排）。
 *   注意这套时序的代价：<b>最长约 60 秒内，调用方仍可能把请求打到已经死掉的实例上</b>。
 *   所以注册中心只是「尽力而为的视图」，真正兜底的是调用方的重试 + 熔断（见实验 4）。
 *
 * 三、客户端缓存：拿不到注册中心时，仍然能用本地缓存转发。
 *   Spring Cloud LoadBalancer 会把实例列表缓存在本地（Nacos 的实现默认约 35 秒刷新一次）。
 *   Nacos 整个挂掉的瞬间，你的服务不会立刻瘫痪——因为它在用上次拿到的副本继续转发。
 *   这是可用性设计的关键一环：<b>注册中心是控制面，不是数据面</b>。
 *   反面教材是「每次请求都去问注册中心」，等于把注册中心拉进了请求链路，
 *   它的每一次抖动都会变成业务的一次超时。
 *
 * 四、为什么 lb:// 比写死 IP 强。
 *   · 写死 IP：扩缩容要改配置重启；实例挂了流量继续打过去；无法灰度；机房迁移全体改配置。
 *   · lb://服务名：实例列表由注册中心维护，客户端拿到列表自己选一个（客户端负载均衡），
 *     还可以叠加权重、同机房优先、健康检查、重试换实例。
 *   一句话：写死 IP 是「把拓扑刻进配置」，lb:// 是「把拓扑交给运行时」。
 * </pre>
 */
@Service
public class DiscoveryLab {

    private static final Logger log = LoggerFactory.getLogger(DiscoveryLab.class);

    private final DiscoveryClient discoveryClient;
    private final LoadBalancerClient loadBalancerClient;
    private final String nacosServerAddr;

    /**
     * 两个客户端都按「可空」注入。
     *
     * <p>为什么可空：这两个 Bean 由 spring-cloud-commons 提供，只要 classpath 里有
     * DiscoveryClient 实现就会出现；但本模块的实验 1~4、6 完全不需要它们，
     * 强行 required=true 会让「DiscoveryClient 没就绪」这个环境问题把整个应用拖挂。
     * 让实验 5 自己降级报错，比让整个模块起不来划算得多。</p>
     */
    public DiscoveryLab(DiscoveryClient discoveryClient, LoadBalancerClient loadBalancerClient,
                        @Value("${spring.cloud.nacos.discovery.server-addr:127.0.0.1:8848}") String nacosServerAddr) {
        this.discoveryClient = discoveryClient;
        this.loadBalancerClient = loadBalancerClient;
        this.nacosServerAddr = nacosServerAddr == null ? "" : nacosServerAddr.trim();
    }

    /**
     * 注册中心"能不能连上"的探针。
     *
     * <p>为什么需要它：{@code discoveryClient.getServices()} 在 Nacos 挂掉时
     * <b>既不抛异常也不报错</b>，它返回一个空列表——于是「注册中心是空的」和
     * 「注册中心连不上」在调用方看来完全一样。这两种情况的处置方式截然不同：
     * 前者说明你的服务没注册上去，要查注册逻辑；后者说明注册中心本身挂了，
     * 要查网络与 Nacos 进程。不做这个区分，运维会被这个空列表骗很久。</p>
     *
     * <p>用裸 Socket 而不是 Nacos SDK：只要一个"端口通不通"的事实，
     * 不依赖客户端的内部状态机，也不会因为探活本身拖慢接口（超时 400ms 封顶）。</p>
     */
    public boolean registryReachable() {
        if (nacosServerAddr.isEmpty()) {
            return false;
        }
        String host = nacosServerAddr;
        int port = 8848;
        int idx = host.lastIndexOf(':');
        if (idx > 0) {
            port = parseIntSafely(host.substring(idx + 1), 8848);
            host = host.substring(0, idx);
        }
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), 400);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                socket.close();
            } catch (Exception ignore) {
                // 关不掉也不影响结论
            }
        }
    }

    private int parseIntSafely(String s, int dft) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return dft;
        }
    }

    /**
     * 列出注册中心里所有服务 + 实例数 + 每个实例的明细。
     * Nacos 不可用时返回空列表和一条说明，不抛异常——页面顶栏的状态灯还要能正常工作。
     */
    public Map<String, Object> services() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> services = new ArrayList<Map<String, Object>>();

        if (discoveryClient == null) {
            out.put("available", false);
            out.put("services", services);
            out.put("totalServices", 0);
            out.put("note", "DiscoveryClient 未注入：检查 classpath 里有没有注册中心客户端");
            return out;
        }

        try {
            List<String> names = discoveryClient.getServices();
            if (names == null) {
                names = new ArrayList<String>();
            }
            for (String name : names) {
                List<ServiceInstance> instances = safeInstances(name);
                Map<String, Object> s = new LinkedHashMap<String, Object>();
                s.put("serviceId", name);
                s.put("instanceCount", instances.size());
                s.put("healthyCount", countHealthy(instances));
                s.put("instances", toInstanceList(instances));
                services.add(s);
            }
            boolean reachable = registryReachable();
            out.put("available", true);
            out.put("registryReachable", reachable);
            out.put("nacosServerAddr", nacosServerAddr);
            out.put("services", services);
            out.put("totalServices", services.size());
            out.put("description", discoveryClient.description());
            if (services.isEmpty() && !reachable) {
                // 这是最容易被误读的一种情况：空列表 ≠ 注册中心是空的
                out.put("note", "读到的<b>服务列表是空的</b>，但 Nacos（" + nacosServerAddr + "）本身也连不上。"
                        + "这两种情况在 getServices() 的返回值上<b>完全一样</b>，处置方式却相反："
                        + "前者要查注册逻辑，后者要查注册中心进程与网络。"
                        + "所以页面顶栏的「Nacos 服务数 0」不要直接理解成「没有服务」");
            } else if (services.isEmpty()) {
                out.put("note", "注册中心连上了，但里面确实一个服务都没有——"
                        + "说明没有任何实例完成过注册，查注册开关与 namespace/group 是否对得上");
            } else {
                out.put("note", "这就是注册中心给你的全部东西：服务名 → 实例列表。"
                        + "实例列表里的 healthy 字段来自心跳，它是「尽力而为」的，不要拿它当强一致视图");
            }
        } catch (RuntimeException e) {
            log.warn("读取 Nacos 服务列表失败：{}", e.getMessage());
            out.put("available", false);
            out.put("services", services);
            out.put("totalServices", 0);
            out.put("error", e.getMessage());
            out.put("note", "读不到注册中心（Nacos 127.0.0.1:8848 未启动时会这样）。"
                    + "真实系统里这种情况不该让业务失败——本地缓存的实例列表还能继续转发，"
                    + "这正是「客户端缓存」存在的意义");
        }
        return out;
    }

    /** 某个服务的全部实例明细。serviceId 为空时返回全部服务名，方便页面给出提示。 */
    public Map<String, Object> instances(String serviceId) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        String sid = serviceId == null ? "" : serviceId.trim();
        out.put("serviceId", sid);

        if (discoveryClient == null) {
            out.put("available", false);
            out.put("instances", new ArrayList<Map<String, Object>>());
            out.put("note", "DiscoveryClient 未注入");
            return out;
        }
        if (sid.isEmpty()) {
            List<String> names;
            try {
                names = discoveryClient.getServices();
            } catch (RuntimeException e) {
                names = new ArrayList<String>();
            }
            out.put("available", false);
            out.put("instances", new ArrayList<Map<String, Object>>());
            out.put("knownServices", names == null ? new ArrayList<String>() : names);
            out.put("note", "serviceId 为空。可选的 serviceId 见 knownServices");
            return out;
        }

        try {
            List<ServiceInstance> list = safeInstances(sid);
            out.put("available", true);
            out.put("instances", toInstanceList(list));
            out.put("instanceCount", list.size());
            out.put("healthyCount", countHealthy(list));
            out.put("note", list.isEmpty()
                    ? "该服务当前没有可用实例。要么没注册，要么已经全部被摘除——"
                            + "这两种情况在调用方看来是一样的：请求会失败，需要重试/兜底"
                    : "实例列表是一次快照。注意每个实例的 instanceId 里带的那串随机后缀——"
                            + "它就是「这一次进程启动」的身份，重启后会变，所以不要拿它做业务上的持久标识");
        } catch (RuntimeException e) {
            log.warn("读取实例列表失败 serviceId={}：{}", sid, e.getMessage());
            out.put("available", false);
            out.put("instances", new ArrayList<Map<String, Object>>());
            out.put("error", e.getMessage());
            out.put("note", "读注册中心失败：" + e.getMessage());
        }
        return out;
    }

    /**
     * 用 LoadBalancerClient 做一次真实的客户端负载均衡选择。
     *
     * <p>为什么这个方法比 services() 有价值：services() 只是把注册中心的表打印出来，
     * 而这里走的是<b>真实调用链上会走的同一条路径</b>——RestTemplate(@LoadBalanced) /
     * WebClient / Feign 在发请求前，做的就是这一件事：choose(serviceId) 拿一个实例，
     * 再用 reconstructURI 把 lb://xxx/path 拼成 http://host:port/path。</p>
     */
    public Map<String, Object> pick(String serviceId) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        String sid = serviceId == null ? "" : serviceId.trim();
        out.put("serviceId", sid);

        if (sid.isEmpty()) {
            out.put("picked", false);
            out.put("note", "serviceId 不能为空");
            return out;
        }
        if (loadBalancerClient == null) {
            out.put("picked", false);
            out.put("note", "LoadBalancerClient 未注入：缺 spring-cloud-starter-loadbalancer 依赖");
            return out;
        }

        try {
            long t0 = System.currentTimeMillis();
            ServiceInstance inst = loadBalancerClient.choose(sid);
            long cost = System.currentTimeMillis() - t0;

            out.put("costMs", cost);
            if (inst == null) {
                out.put("picked", false);
                out.put("note", "没有可用实例：负载均衡器从（本地缓存的）实例列表里挑不出一个。"
                        + "常见原因：服务没注册、实例全部不健康、或者本地缓存还没刷新");
                return out;
            }

            out.put("picked", true);
            out.put("instanceId", inst.getInstanceId());
            out.put("host", inst.getHost());
            out.put("port", inst.getPort());
            out.put("uri", String.valueOf(inst.getUri()));
            out.put("metadata", inst.getMetadata());
            // 把 lb:// 还原成真实 URL，演示「服务名是怎么变成 IP:PORT 的」
            URI lbUri = URI.create("lb://" + sid + "/dist/state");
            out.put("lbUri", lbUri.toString());
            URI rebuilt = loadBalancerClient.reconstructURI(inst, lbUri);
            out.put("reconstructedUri", String.valueOf(rebuilt));
            // Nacos 的 ServiceInstance.scheme 默认是空的（它不知道自己该走 http 还是 https），
            // 于是 reconstructURI 会保留原来的 lb:// 前缀，只把 host:port 换掉。
            // 这不是 bug，是框架把「协议」这件事留给了负载均衡器配置。
            // 真实调用链里，RestTemplate/WebClient 用的是 LoadBalancerInterceptor + 一个
            // 带 http/https 的 ServiceInstance，所以最终发出的请求是正常的 http://host:port。
            out.put("scheme", inst.getScheme());
            out.put("reconstructedNote", "注意还原结果可能仍是 lb://host:port："
                    + "Nacos 实例的 scheme 是空的（它不知道自己该走 http 还是 https），"
                    + "reconstructURI 只在 scheme 存在时才替换协议。不是 bug——"
                    + "真实调用链里 RestTemplate/WebClient 会带上协议再做还原");
            out.put("why", "为什么选它：客户端负载均衡默认用轮询（RoundRobin）在本地实例列表上取下一个，"
                    + "Nacos 场景下还会叠加权重与同集群优先。关键点是<b>这个选择在客户端完成</b>，"
                    + "没有经过任何中间代理——所以它快，但也意味着每个客户端各选各的，"
                    + "全局的均衡性依赖每个客户端都看到接近的实例列表");
            out.put("note", "重复点几次会看到选中的实例在变——这就是轮询。"
                    + "把服务扩到 2 个实例再看，你会看到它交替落在两个 host:port 上");
        } catch (RuntimeException e) {
            log.warn("负载均衡选择失败 serviceId={}：{}", sid, e.getMessage());
            out.put("picked", false);
            out.put("error", e.getMessage());
            out.put("note", "负载均衡选择失败：" + e.getMessage());
        }
        return out;
    }

    /**
     * 本实例自己的注册信息。
     * 直接读服务端视角的 instances(自己)，比读本地配置更能证明「我确实注册上去了」。
     */
    public Map<String, Object> self() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        String selfName = "lab-distributed";
        out.put("serviceId", selfName);

        if (discoveryClient == null) {
            out.put("registered", false);
            out.put("note", "DiscoveryClient 未注入");
            return out;
        }

        try {
            List<ServiceInstance> list = safeInstances(selfName);
            out.put("registered", !list.isEmpty());
            out.put("instanceCount", list.size());
            out.put("instances", toInstanceList(list));
            out.put("note", list.isEmpty()
                    ? "注册中心里还看不到自己：要么 Nacos 没启动，要么刚启动还没完成注册（通常 1~2 秒内）"
                    : "把自己也当成一个普通实例来看——它和别的实例走的是完全一样的注册/心跳/摘除流程，"
                            + "没有任何特殊身份。理解这一点，你就理解了「无中心」的含义");
        } catch (RuntimeException e) {
            out.put("registered", false);
            out.put("error", e.getMessage());
            out.put("note", "读注册信息失败：" + e.getMessage());
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private List<ServiceInstance> safeInstances(String serviceId) {
        List<ServiceInstance> list = discoveryClient.getInstances(serviceId);
        return list == null ? new ArrayList<ServiceInstance>() : list;
    }

    private int countHealthy(List<ServiceInstance> list) {
        int n = 0;
        for (ServiceInstance inst : list) {
            Map<String, String> meta = inst.getMetadata();
            // Nacos 会把健康状态放进 metadata 或靠实例列表本身过滤；这里以「能拿到」为准，
            // 只要 metadata 里显式标了 false 才算不健康。
            if (meta == null || !"false".equalsIgnoreCase(meta.get("healthy"))) {
                n++;
            }
        }
        return n;
    }

    private List<Map<String, Object>> toInstanceList(List<ServiceInstance> list) {
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>();
        for (ServiceInstance inst : list) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("instanceId", inst.getInstanceId());
            m.put("host", inst.getHost());
            m.put("port", inst.getPort());
            m.put("uri", String.valueOf(inst.getUri()));
            m.put("metadata", inst.getMetadata() == null ? new LinkedHashMap<String, String>() : inst.getMetadata());
            Map<String, String> meta = inst.getMetadata();
            m.put("healthy", meta == null || !"false".equalsIgnoreCase(meta.get("healthy")));
            m.put("secure", inst.isSecure());
            result.add(m);
        }
        return result;
    }
}
