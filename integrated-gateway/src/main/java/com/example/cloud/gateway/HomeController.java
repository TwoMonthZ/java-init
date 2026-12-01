package com.example.cloud.gateway;

import java.net.URI;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 入口跳转：{@code /demo} → {@code /index.html}、{@code /rbac} → {@code /rbac.html}、
 * {@code /netty} → {@code /netty.html}。
 *
 * <p>单体时代这一步由 yqt 服务的 PageController 完成。演示页现在是网关自己的静态资源，
 * 所以跳转也留在网关，不再绕一圈到下游服务。</p>
 *
 * <p>{@code /rbac} 是权限管理台的入口：页面本身是一张静态页（放在网关的 static 下），
 * 它调用的 {@code /auth/**} 接口才走网关路由转发到 8084 的权限服务。
 * 这样即使权限服务没起来，页面也能打开并给出"服务未就绪"的提示，
 * 而不是整个演示台直接 404。</p>
 *
 * <p>{@code /netty} 同理：页面是网关的静态资源，{@code /netty/**} 的接口转发到 8085。
 * 页面能测的那两个 TCP 端口（9099/9098）不经过网关——它们是裸 TCP，
 * 由 Netty 学习服务自己用 Netty 客户端去连。</p>
 *
 * <p>注意：网关是 WebFlux 技术栈，但 {@code @RestController} 在 WebFlux 下同样可用
 * （方法返回普通对象即可，框架会包成 Mono），不需要额外的响应式类型。</p>
 */
@RestController
public class HomeController {

    @GetMapping("/demo")
    public ResponseEntity<Void> demo() {
        return redirect("/index.html");
    }

    /** 权限管理台入口 */
    @GetMapping("/rbac")
    public ResponseEntity<Void> rbac() {
        return redirect("/rbac.html");
    }

    /** Netty 学习台入口 */
    @GetMapping("/netty")
    public ResponseEntity<Void> netty() {
        return redirect("/netty.html");
    }

    /** 根路径也直接给演示页，省得演示时还要记路径。 */
    @GetMapping("/")
    public ResponseEntity<Void> root() {
        return redirect("/index.html");
    }

    private static ResponseEntity<Void> redirect(String location) {
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create(location))
                .build();
    }
}
