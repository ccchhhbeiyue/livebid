package com.chaos.livebid;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 用户服务启动入口（端口 8081）。
 * <p>
 * 【为什么启动类放 {@code com.chaos.livebid} 根包而不是 user 子包】
 * {@code @SpringBootApplication} 的默认组件扫描范围是启动类所在包及其子包，
 * 且组件扫描<b>跨 jar</b>：放在根包下，common（ClockConfig/SecretConfigGuard）、
 * web-support（GlobalExceptionHandler/UserHeaderFilter/CurrentUserApiImpl）、
 * auth（JwtConfig）、以及本模块的 controller/service 才能被同一套默认扫描全部捡起。
 * 若放在 {@code com.chaos.livebid.user}，共享模块的 Bean 会静默不注册（不报错，只表现为 404/缺 Bean）。
 */
@SpringBootApplication
public class UserApplication {

    public static void main(String[] args) {
        SpringApplication.run(UserApplication.class, args);
    }
}
