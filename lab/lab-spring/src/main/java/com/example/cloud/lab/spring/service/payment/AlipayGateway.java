package com.example.cloud.lab.spring.service.payment;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 支付宝通道。
 *
 * <p><b>bean 名怎么来的</b>：类名首字母小写，{@code AlipayGateway -> alipayGateway}。
 * 这个名字必须和 {@code DiLab} 里的字段名一模一样，实验 2 的"A 按字段名兜底"才演示得出来。
 * 换个字段名试试：Spring 会立刻抛 {@code NoUniqueBeanDefinitionException}。</p>
 *
 * <p><b>坑：{@code @Order} 不负责"选一个"</b>。它只决定注入 {@code List}/{@code Map} 时的排列顺序，
 * 对"注入单个 bean 时挑谁"没有任何影响——后者是 {@code @Primary} / {@code @Qualifier} / 字段名的活。
 * 这两个机制经常被混为一谈，所以这里特意用 {@code @Order} 把顺序钉死，
 * 好让页面上 List 的顺序是稳定可解释的、而不是"碰巧"。</p>
 */
@Component
@Order(1)
public class AlipayGateway implements PaymentGateway {

    @Override
    public String name() {
        return "alipayGateway";
    }

    @Override
    public String scene() {
        return "国内 C 端扫码 / APP 支付，费率与结算周期最成熟";
    }
}
