package com.example.cloud.lab.netty;

import com.example.cloud.lab.netty.config.NettyProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;

/**
 * Netty 学习服务（HTTP 8085）。
 *
 * <p>这个服务里同时跑了两个 <b>Netty TCP 服务器</b>，它们做同一件事（响应文本命令），
 * 唯一的区别是<b>业务代码在哪个线程上执行</b>：</p>
 *
 * <pre>
 *   HTTP 8085  ── 教学接口（Spring MVC），用来观察和驱动两个 TCP 服务
 *     ├── /netty/state   两服务运行状态与计数器
 *     ├── /netty/probe   单发一条命令
 *     └── /netty/lab/*   三个实验室：延迟对比 / ByteBuf / 管线
 *
 *   TCP 9099  "blocking"  业务代码直接跑在 EventLoop 线程上
 *   TCP 9098  "offloaded" 业务代码提交到独立的业务线程池（默认 4 线程）
 * </pre>
 *
 * <p><b>为什么要两个服务对照</b>：Netty 的高性能来自"少量 EventLoop 线程 + 非阻塞 IO"，
 * 但这个优势很容易被一行阻塞代码毁掉。同一个 {@code SLOW 300} 命令并发 8 次：</p>
 * <ul>
 *   <li>blocking 上约 2400ms —— 8 个请求排队等同一个 EventLoop 线程，
 *       而且这期间该线程上<b>其它所有连接</b>的读写都被卡住；</li>
 *   <li>offloaded 上约 600ms（8 并发 / 4 业务线程 = 2 轮）—— EventLoop 立刻返回去处理 IO，
 *       只有业务线程池在忙。</li>
 * </ul>
 * <p>这个对比不是背概念，是页面上按一下按钮就能测出来的数字。</p>
 *
 * <p><b>为什么单独开一个服务而不是塞进现有服务</b>：它有自己独立的端口段（9098/9099）、
 * 独立的线程模型、且需要故意制造"慢请求"，跟业务服务的健康指标是相反的诉求。
 * 放在一起会让"这个服务该不该报警"变得无法判断。</p>
 */
@SpringBootApplication
@EnableDiscoveryClient
@EnableConfigurationProperties(NettyProperties.class)
public class NettyServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(NettyServiceApplication.class, args);
    }
}
