package com.chaos.livebid.file;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 文件模块装配点（2-2）：启用 {@link UploadProperties}，并把上传目录挂成公开静态资源。
 * <p>
 * 【为什么用 @EnableConfigurationProperties 而不是 @ConfigurationPropertiesScan】
 * 与 AuctionConfig / OrderConfig 同款纪律：在使用处声明"本模块启用哪份 properties"，
 * 依赖关系读代码即得；全局扫描会让"哪些配置类生效"变成隐式知识。
 * <p>
 * 【为什么静态映射与 JwtAuthFilter 白名单必须成对出现】
 * 资源映射解决"请求 /uploads/xx.jpg 去哪个目录找文件"，白名单解决"匿名能不能看"：
 * 少了白名单，{@code <img>} 请求（标签带不了 Authorization 头）会被 401 拦下；
 * 少了映射，过了鉴权也是 404。两者是不同层的开关，缺一不可。
 * <p>
 * 【为什么资源位置要绝对化并补尾斜杠】
 * Spring 把 addResourceLocations 的字符串按"目录"解析且要求以 / 结尾；
 * {@code Path.toUri()} 对不存在的目录不会补尾斜杠，直接拼上去会被当成一个文件名前缀，
 * 表现是图片全部 404。先绝对化 normalize，再确保以 / 结尾。
 */
@Configuration
@EnableConfigurationProperties(UploadProperties.class)
public class UploadConfig implements WebMvcConfigurer {

    private final UploadProperties properties;

    public UploadConfig(UploadProperties properties) {
        this.properties = properties;
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        Path root = Paths.get(properties.dir()).toAbsolutePath().normalize();
        String location = root.toUri().toString();
        if (!location.endsWith("/")) {
            location += "/";
        }
        registry.addResourceHandler(FileStorageService.URL_PREFIX + "**")
                .addResourceLocations(location);
    }
}
