package com.chaos.livebid.file;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code livebid.upload.*} 配置段的绑定对象（2-2）。
 * <p>
 * 【为什么用 record + 紧凑构造器校验】
 * 与 auction 的 {@code AuctionRuleProperties}、order 的 {@code OrderProperties} 同款：
 * 配置在启动后只读，record 不可变正好表达；缺项在<b>绑定那一刻</b>就让启动失败并带上中文说明。
 * 默认值放在 application.yml（{@code ${UPLOAD_DIR:uploads}}），这里只负责"给什么就校验什么"，
 * 避免同一份缺省在两处出现、改一处忘一处。
 * <p>
 * 【为什么目录是配置而不是常量】
 * 本机默认 {@code uploads} 相对启动工作目录；生产要挂持久化卷（容器重建不丢图），
 * 部署形态差异天然属于环境配置，必须外置。
 *
 * @param dir 上传文件落盘根目录（相对工作目录或绝对路径）
 */
@ConfigurationProperties(prefix = "livebid.upload")
public record UploadProperties(String dir) {

    public UploadProperties {
        if (dir == null || dir.isBlank()) {
            throw new IllegalArgumentException("livebid.upload.dir 不能为空");
        }
    }
}
