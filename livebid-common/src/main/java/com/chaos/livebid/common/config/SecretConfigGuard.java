package com.chaos.livebid.common.config;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 敏感配置占位符守卫。
 * <p>
 * 【为什么要专门写这个类】
 * application.yml 里写的是 {@code username: ${DB_USERNAME}}，本意是"没配环境变量就别启动"。
 * 2026-11-26 实测：它确实会失败，但 Spring 里有两条行为相反的占位符解析路径：
 * <table border="1" summary="两条解析路径">
 *   <tr><th>路径</th><th>遇到无法解析的占位符时</th><th>你看到的错误</th></tr>
 *   <tr><td>@ConfigurationProperties 绑定，再到 Hikari</td>
 *       <td>宽松：字面量原样往下传</td>
 *       <td>Access denied for user '${DB_USERNAME}'@'localhost'</td></tr>
 *   <tr><td>Environment.getProperty()</td>
 *       <td>严格：resolveRequiredPlaceholders 抛 PlaceholderResolutionException</td>
 *       <td>一大片嵌套堆栈，仍然不告诉你是环境变量没设</td></tr>
 * </table>
 * 两条路径都不会说出"请设置 DB_USERNAME 环境变量"这句真话；
 * 而 {@code mvn spring-boot:run} 在应用启动失败时依旧打印 BUILD SUCCESS、退出码 0，
 * 连"构建失败"这个信号都没有。
 * <p>
 * 结论：不要把安全属性寄托在"框架应该会拦下来"的假设上。缺保护就自己补一道，
 * 而且要补在<b>比下游错误更早、信息更准</b>的位置 —— 启动阶段就是这个位置。
 * <p>
 * 【为什么不自己判断，而是接住框架异常】
 * 最早版本是"先 getProperty 再查 contains"，结果先被框架的 PlaceholderResolutionException
 * （它 extends IllegalArgumentException）炸掉，自定义提示根本没机会输出。
 * 正确做法是把框架异常当作"占位符未解析"的信号接住，再翻译成可执行指引，
 * 而不是和它抢判断。contains 那条分支保留，用来接住宽松路径漏下来的情况。
 * <p>
 * 【为什么用显式配对而不是从值里解析占位符名】
 * 上一版试图从 {@code ${DB_USERNAME}} 里截取环境变量名，但既然 getProperty 会抛异常，
 * 就拿不到原始值，只能退化成"硬编码猜键名"。
 * 配置项与环境变量的对应关系本来就是<strong>我们的设计决定</strong>，
 * 应该显式声明出来，而不是从配置文件文本里反向侦察。
 * <p>
 * 【为什么放在 livebid-common，以及它凭什么能被扫描到】
 * 每个将来拆出去的微服务都需要同一道检查，放 common 里只实现一次。
 * 它靠 {@code @Component} 被 livebid-app 的组件扫描捡起来：
 * {@code @SpringBootApplication} 位于 {@code com.chaos.livebid}，
 * 默认扫描范围是 {@code com.chaos.livebid.**}，而组件扫描是<b>跨 jar</b> 的
 * （它扫的是 classpath 上所有匹配 basePackage 路径的资源，不区分来自哪个模块）。
 * <p>
 * ⚠ 反过来说：如果 common 的包名不在 {@code com.chaos.livebid} 之下
 * （比如写成 {@code com.chaos.common}），本类就会<b>静默地不被注册</b> ——
 * 不报错、不告警、守卫彻底失效，只有等到凭证真的漏配时才会发现。
 * 这是多模块拆分最高频的翻车点，也是"能启动 ≠ 配置生效"的又一个实例。
 */
@Slf4j
@Component
public class SecretConfigGuard {

    /**
     * 一项必填配置：它在 yml 里的键，以及它应当来自哪个环境变量。
     * 用 record 而不是 Map，是因为这里需要的是"有序 + 两个字段"，
     * Map 会把顺序交给实现类决定，而报错时先报账号还是先报密码是有意义的。
     */
    private record RequiredProperty(String configKey, String envVarName) {
    }

    /**
     * 只列"缺失即无法安全运行"的项，不做通用配置校验器 ——
     * 通用化会把这条明确的立场（启动前必须确认凭证来源）稀释成一个含糊的框架。
     */
    private static final List<RequiredProperty> REQUIRED_PROPERTIES = List.of(
            new RequiredProperty("spring.datasource.username", "DB_USERNAME"),
            new RequiredProperty("spring.datasource.password", "DB_PASSWORD")
    );

    private final Environment environment;

    public SecretConfigGuard(Environment environment) {
        this.environment = environment;
    }

    @PostConstruct
    void validate() {
        // 阶段4 微服务化后：并非每个服务都连数据库（网关不引共享配置，notify/platform/file 也不引 JDBC）。
        // 未声明 spring.datasource.url 的服务直接跳过 —— 本守卫只负责「连库的服务不许缺账密」，
        // 而不是要求每个进程都必须带 DB 凭证（否则网关启动会被误杀）。
        if (!environment.containsProperty("spring.datasource.url")) {
            log.debug("未配置 spring.datasource.url，跳过敏感配置检查");
            return;
        }
        for (RequiredProperty required : REQUIRED_PROPERTIES) {
            String value;
            try {
                value = environment.getProperty(required.configKey());
            } catch (RuntimeException ex) {
                // 严格路径：占位符解不了时框架在这里抛异常。
                // 它的 message 只说"解不了"，不说"去设哪个环境变量"，所以接住后翻译。
                throw new IllegalStateException(message(required,
                        "占位符无法解析，框架抛出 " + ex.getClass().getSimpleName()), ex);
            }
            if (value == null || value.isBlank()) {
                throw new IllegalStateException(message(required, "该配置项未设置或为空"));
            }
            if (value.contains("${")) {
                // 宽松路径：占位符没被解析，值本身就是字面量。
                // 两种情况都绝不打印 value，避免把密码片段写进日志和终端。
                throw new IllegalStateException(message(required,
                        "值里仍含有 ${ 字面量"));
            }
        }
        // 只报"检查过了"和检查了几项，不报值。
        // 日志会被采集、被转发、被截图，它不是只有你和你的机器在看。
        log.info("敏感配置检查通过：{} 项已确认来源为环境变量", REQUIRED_PROPERTIES.size());
    }

    /**
     * 错误信息的全部意义是"让下一个人不用再问我"，所以直接给出可复制的命令。
     */
    private String message(RequiredProperty required, String reason) {
        return """
                启动中止：%s %s。

                livebid 的仓库里不保存任何凭证，数据库账密必须由环境变量提供。
                本机首次配置（PowerShell，User 级，一次性）：
                    [Environment]::SetEnvironmentVariable('%s', '<你的值>', 'User')

                配完还有两个坑，它们制造了 90%% 的"我明明设了却还说没设"：
                1. 必须重启 IDEA。IDEA 只在自身启动时继承一次系统环境变量，
                   不重启则它派生出来的运行进程仍然读不到新值。
                2. 已经开着的终端会话也不会刷新，它的 environment 块是会话启动时的快照。
                   当前会话内可临时补上（注意 SetEnvironmentVariable 指定 'User' 时
                   只写注册表，对当前进程无效；setx 同理）：
                       $env:%s=[Environment]::GetEnvironmentVariable('%s','User')

                配置项：%s
                需要的环境变量：%s
                """.formatted(
                required.configKey(), reason,
                required.envVarName(),
                required.envVarName(), required.envVarName(),
                required.configKey(), required.envVarName());
    }
}
