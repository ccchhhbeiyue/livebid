package com.chaos.livebid.room.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 直播间域 Bean 的装配点（2-3 引入直播流配置）。
 * <p>
 * 与 AuctionConfig / UploadConfig 同款纪律：在使用处显式声明"本模块启用哪份 properties"，
 * 不做全局扫描，依赖关系读代码即得。
 */
@Configuration
@EnableConfigurationProperties(LiveStreamProperties.class)
public class RoomConfig {
}
