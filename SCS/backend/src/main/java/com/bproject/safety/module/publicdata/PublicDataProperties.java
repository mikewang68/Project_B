package com.bproject.safety.module.publicdata;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 公共底座设备数据接收配置。
 * 保留 HTTP 历史补读与状态观测参数（实时消息链路待后续统一接入 Coreflux MQTT）；
 * 令牌仅经环境变量 PUBLIC_DATA_HTTP_TOKEN 注入，严禁写入仓库。
 */
@ConfigurationProperties(prefix = "app.public-data")
public record PublicDataProperties(
        boolean enabled,
        String httpBaseUrl,
        String httpToken,
        boolean backfillEnabled,
        int backfillPageSize) {

    public PublicDataProperties {
        if (httpBaseUrl == null || httpBaseUrl.isBlank()) httpBaseUrl = "http://127.0.0.1:38121";
        if (backfillPageSize <= 0 || backfillPageSize > 100) backfillPageSize = 100;
    }
}
