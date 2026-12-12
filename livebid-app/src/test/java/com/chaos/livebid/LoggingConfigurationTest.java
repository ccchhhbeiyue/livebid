package com.chaos.livebid;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 logback-spring.xml 的 ERROR 分流是否真的生效（阶段0-6/1）。
 * <p>
 * 【为什么需要这个测试】
 * 配好 ERROR_FILE appender 之后，logs/livebid-error.log 是一个 0 字节文件。
 * 但 0 字节什么都证明不了 —— 它既可能是「LevelFilter 正确挡掉了所有非 ERROR」，
 * 也可能是「appender 根本没写成功」或「filter 写错了、只是恰好没有 ERROR 经过」。
 * 三种情况在文件系统上完全一样。
 * <p>
 * 所以必须主动制造一条 WARN 和一条 ERROR，然后断言：
 * WARN 进了主日志但<b>没有</b>进 error 文件，ERROR 两个文件都进了。
 * 那条 doesNotContain 才是本测试真正的价值所在 —— 它否证的是
 * {@code onMismatch} 的默认值 NEUTRAL（不表态、等于放行）带来的静默失效。
 * <p>
 * 【为什么用 properties 覆盖日志路径，而不是直接读 logs/ 下的文件】
 * 两个原因。其一：Logback 的 FileAppender 默认不是 prudent 模式，
 * 若此时另有正在运行的实例（mvn spring-boot:run）持有同一个文件句柄，
 * 两个 JVM 会互相覆盖、输出交错，测试结果不可信。
 * 写到 target/test-logs/ 下就彻底隔离了，而且 target/ 已被 gitignore 忽略、
 * mvn clean 会顺手清掉。
 * <p>
 * 其二更重要：这两行 properties 本身就在验证 logback-spring.xml 里的一个承诺 ——
 * {@code <springProperty source="logging.file.name">} 与
 * {@code <springProperty source="livebid.log.error-file">} 意味着
 * 「改配置属性就能改路径，不必动 XML」。如果哪天有人把路径硬编码回 XML，
 * 这个测试会立刻因为找不到文件而失败，而不是静默地写到别处去。
 * <p>
 * 注意第二个键 {@code livebid.log.error-file} 在 application.yml 里<b>并不存在</b>，
 * XML 里靠 defaultValue 兜底。此处显式赋值正好覆盖了「yml 里加这个键能否生效」
 * 这条尚未被走过的分支。
 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-logs/livebid.log",
        "livebid.log.error-file=target/test-logs/livebid-error.log"
})
class LoggingConfigurationTest {

    private static final Logger log = LoggerFactory.getLogger(LoggingConfigurationTest.class);

    @Test
    void warnGoesToMainLogOnlyWhileErrorGoesToBoth() throws IOException {
        // marker 带 nanoTime：mvn test 可能反复跑，日志文件是追加模式，
        // 没有唯一标记就无法区分「这一行是本次写的」还是「上次留下的」—— 
        // 后者会让 doesNotContain 变成一个永远为真的假断言。
        String marker = "LOGBACK-VERIFY-" + System.nanoTime();

        log.warn("{} warn-line", marker);
        log.error("{} error-line", marker);

        // Logback 的 FileAppender 默认 immediateFlush=true，
        // 每条日志写完立即 flush 到磁盘，所以这里不需要等待或手动刷缓冲。
        // 若将来为了性能把它改成 false，本测试会开始偶发失败 ——
        // 那时需要在断言前显式 flush LoggerContext。
        String main = Files.readString(Path.of("target/test-logs/livebid.log"), StandardCharsets.UTF_8);
        String error = Files.readString(Path.of("target/test-logs/livebid-error.log"), StandardCharsets.UTF_8);

        // 主日志收全部级别：ERROR_FILE 是「额外一份」，不是「把 ERROR 搬走」。
        // 若这里断言主日志不含 ERROR，就等于要求 appender 之间互斥 ——
        // 那样排障时反而要在两个文件之间来回拼接时间线。
        assertThat(main).contains(marker + " warn-line");
        assertThat(main).contains(marker + " error-line");

        assertThat(error).contains(marker + " error-line");

        // ★ 本测试最关键的一条：WARN 绝不能出现在 ERROR 专用文件里。
        assertThat(error).doesNotContain(marker + " warn-line");
    }
}
