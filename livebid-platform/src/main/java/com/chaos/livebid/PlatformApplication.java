package com.chaos.livebid;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 直播平台适配服务启动入口（端口 8086）：平台防腐层 + 模拟适配器 + 平台同步事件消费。
 * 启动类放 {@code com.chaos.livebid} 根包的扫描理由见 UserApplication 注释。
 */
@SpringBootApplication
public class PlatformApplication {

    public static void main(String[] args) {
        SpringApplication.run(PlatformApplication.class, args);
    }
}
