package com.example.yqt;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

import com.example.yqt.config.YqtProperties;

/**
 * 一轻通（用友协同办公平台）待办 / 通知 / 预警 集成示例。
 *
 * <p>启动后打开 http://localhost:8088/demo 即可逐条触发接口；
 * 默认指向本进程里的 /mock 网关，不依赖外网。</p>
 */
@SpringBootApplication
@EnableConfigurationProperties(YqtProperties.class)
public class YqtApplication {

    public static void main(String[] args) {
        SpringApplication.run(YqtApplication.class, args);
    }
}
