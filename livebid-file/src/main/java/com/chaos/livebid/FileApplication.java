package com.chaos.livebid;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 文件服务启动入口（端口 8087）：媒体上传与 /uploads/** 静态资源访问。
 * 启动类放 {@code com.chaos.livebid} 根包的扫描理由见 UserApplication 注释。
 */
@SpringBootApplication
public class FileApplication {

    public static void main(String[] args) {
        SpringApplication.run(FileApplication.class, args);
    }
}
