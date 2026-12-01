package com.example.cloud.app.yqt.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 页面入口：{@code /} 由 static/index.html 直接提供，这里再给一个短地址 /demo。
 */
@Controller
public class PageController {

    @GetMapping("/demo")
    public String demo() {
        return "redirect:/index.html";
    }
}
