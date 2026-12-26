package com.bproject.safety.module.wms;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(WmsIntegrationProperties.class)
public class WmsIntegrationConfiguration {
}
