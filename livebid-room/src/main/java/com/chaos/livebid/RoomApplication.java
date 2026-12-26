package com.chaos.livebid;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 直播间服务启动入口（端口 8082）。
 * 启动类放 {@code com.chaos.livebid} 根包的扫描理由见 UserApplication 注释。
 */
@SpringBootApplication
public class RoomApplication {

    public static void main(String[] args) {
        SpringApplication.run(RoomApplication.class, args);
    }
}
