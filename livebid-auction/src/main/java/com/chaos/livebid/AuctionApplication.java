package com.chaos.livebid;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 竞拍服务启动入口（端口 8083）。
 * 启动类放 {@code com.chaos.livebid} 根包的扫描理由见 UserApplication 注释。
 * <p>
 * 额外扫描源：livebid-remote 的 Feign 客户端通过 {@code RemoteClientConfig} 上的
 * {@code @EnableFeignClients} 注册（不依赖启动类上的注解）。
 */
@SpringBootApplication
public class AuctionApplication {

    public static void main(String[] args) {
        SpringApplication.run(AuctionApplication.class, args);
    }
}
