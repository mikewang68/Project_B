package com.bproject.safety.module.publicdata;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 启用公共底座设备数据接收配置（保留 HTTP 历史补读与状态观测，实时消息待后续接入 Coreflux MQTT）。 */
@Configuration
@EnableConfigurationProperties(PublicDataProperties.class)
public class PublicDataConfiguration {
}
