package com.example.cloud.platform.gateway;

import java.net.URI;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * 入口跳转。所有实验台的页面都是网关自己的静态资源（{@code classpath:/static/}），
 * 这里只负责"短路径 → 具体 html"的映射，方便记。
 *
 * <p>为什么页面放网关而不是放各自的 lab 服务：页面是纯静态文件，放网关可以做到
 * <b>服务没起来页面也能打开</b>（页面自己再去探测接口，探测不到就提示未就绪），
 * 而不是整站直接 404。同时也省掉了给每个 lab 服务配一套静态资源配置的重复劳动。</p>
 *
 * <p>短路径清单：</p>
 * <ul>
 *   <li>{@code /} → home.html —— 学习工程总入口（模块导航 + 状态探测）</li>
 *   <li>{@code /demo} → index.html —— 一轻通业务演示台</li>
 *   <li>{@code /rbac} → rbac.html —— RBAC 权限管理台</li>
 *   <li>{@code /netty} → netty.html —— Netty 学习控制台</li>
 *   <li>{@code /redis} → redis.html —— Redis 深水区实验台</li>
 *   <li>{@code /mq} {@code /dist} {@code /web} {@code /spring} {@code /ops} —— 其余 lab 实验台</li>
 * </ul>
 *
 * <p>注意：网关是 WebFlux 技术栈，但 {@code @RestController} 在 WebFlux 下同样可用
 * （方法返回普通对象即可，框架会包成 Mono），不需要额外的响应式类型。</p>
 */
@RestController
public class HomeController {

    /**
     * 允许用短路径直达的页面名（不含 .html 后缀）。
     *
     * <p>做成白名单而不是"任意名字 + .html"的拼接，是因为后者等于把静态目录
     * 变成一个开放的文件代理：将来 static 下放了配置文件（比如某个 xxx.json），
     * 就会通过 /xxx 被直接读到。白名单多写一行，换掉一整类隐患。</p>
     */
    private static final Set<String> PAGES = new HashSet<String>(Arrays.asList(
            "home", "index", "rbac", "netty", "redis", "mq", "dist", "web", "spring", "ops"));

    /** 根路径给学习工程总入口。 */
    @GetMapping("/")
    public ResponseEntity<Void> root() {
        return redirect("/home.html");
    }

    /** 一轻通业务演示台（原来单体时代的入口，保留不变）。 */
    @GetMapping("/demo")
    public ResponseEntity<Void> demo() {
        return redirect("/index.html");
    }

    /** 权限管理台入口。 */
    @GetMapping("/rbac")
    public ResponseEntity<Void> rbac() {
        return redirect("/rbac.html");
    }

    /** Netty 学习台入口。 */
    @GetMapping("/netty")
    public ResponseEntity<Void> netty() {
        return redirect("/netty.html");
    }

    /** Redis 深水区实验台入口。 */
    @GetMapping("/redis")
    public ResponseEntity<Void> redis() {
        return redirect("/redis.html");
    }

    /**
     * 其余 lab 实验台统一走这一个映射：{@code /mq} → {@code /mq.html} 等。
     *
     * <p>只匹配单段路径（{@code [a-z]+}），所以 {@code /redis/state} 这类
     * 接口请求不会被它抢走——那些由网关的 {@code lb://} 路由转发给下游服务。</p>
     */
    @GetMapping("/{page:[a-z]+}")
    public ResponseEntity<Void> page(@PathVariable("page") String page) {
        if (!PAGES.contains(page)) {
            return ResponseEntity.notFound().build();
        }
        return redirect("/" + page + ".html");
    }

    private static ResponseEntity<Void> redirect(String location) {
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create(location))
                .build();
    }
}
