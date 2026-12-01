package com.example.cloud.lab.spring.service.payment;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 微信支付通道。
 *
 * <p>它存在的意义只有一个：给实验 2 的候选列表再加一个成员，逼出
 * "必须用 {@code @Qualifier} 才能确定注入谁"的场景。同时它的 bean 名
 * {@code wechatGateway} 被 {@code @Qualifier("wechatGateway")} 直接点名，
 * 用来对比"A 方案（字段名兜底）"和"B 方案（显式点名）"的差别。</p>
 */
@Component
@Order(2)
public class WechatGateway implements PaymentGateway {

    @Override
    public String name() {
        return "wechatGateway";
    }

    @Override
    public String scene() {
        return "微信生态内支付：公众号 / 小程序 / 企业付款，依赖 openid";
    }
}
