package com.chaos.livebid;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * API 网关启动入口（端口 8080）：统一入口 + JWT 鉴权 + 路由转发。
 * <p>
 * 网关是 WebFlux 响应式栈，不依赖 livebid-web-support（不能带 spring-webmvc），
 * 只扫描 common（ClockConfig）、auth（JwtConfig/JwtTokenProvider）与本模块的
 * 路由/鉴权过滤器。路由与鉴权实现在阶段4 p5 落盘。
 */
@SpringBootApplication
public class GatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
