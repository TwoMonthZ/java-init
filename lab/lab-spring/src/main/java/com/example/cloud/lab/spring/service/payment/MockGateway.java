package com.example.cloud.lab.spring.service.payment;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 假网关：不联网、立即返回。
 *
 * <p><b>为什么工程里一定要有一个这样的实现</b>：它让"本地启动 / 单元测试 / CI"
 * 都不必碰第三方支付接口。这正是策略模式在真实项目里最常见的收益——
 * 不是"以后可能换实现"，而是"测试时能换实现"。新增这个类时，
 * {@code DiLab} 一行都不用改，它自己就会出现在 {@code List} 和 {@code Map} 里，
 * 这是"集合注入 + 策略模式"最直接的证据。</p>
 */
@Component
@Order(3)
public class MockGateway implements PaymentGateway {

    @Override
    public String name() {
        return "mockGateway";
    }

    @Override
    public String scene() {
        return "本地与 CI 用的假通道：不联网、立即成功，用来替换真实支付";
    }
}
