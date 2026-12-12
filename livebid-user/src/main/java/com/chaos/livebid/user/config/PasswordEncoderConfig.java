package com.chaos.livebid.user.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 密码哈希算法的唯一配置点。
 * <p>
 * 【为什么是 Bean 而不是实现类里 new 一个静态字段】
 * 注册要哈希、登录要比对、阶段1-1 之后的改密码也要比对 ——
 * 三处必须用<b>同一个算法同一个 cost</b>。散落在各处 new，
 * 就会出现"注册用 cost 10、登录用 cost 12"这种比对永远失败的故障，
 * 而且因为两边代码都"看起来对"，极难定位。
 * 收成 Bean 后，算法与强度只在这一行存在。
 * <p>
 * 【cost = 10 的依据】
 * cost 每加 1，哈希耗时翻倍。10 在现代笔记本上约 50~100ms：
 * 对一次登录请求无感（用户感知阈值在 200ms 以上），
 * 对爆破者则是每秒只能试十几次而不是几十亿次。
 * 调高到 14（约 1s）会先拖垮自己的登录接口 ——
 * 阶段2 压测会给出真实数字，届时再调，现在不猜。
 * <p>
 * 【为什么返回类型写 PasswordEncoder 接口】
 * 调用方只该知道"能哈希、能比对"，不该知道是 BCrypt。
 * 将来若要升级到 Argon2，只改这一个 Bean 的构造，调用方零改动。
 */
@Configuration
public class PasswordEncoderConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(10);
    }
}
