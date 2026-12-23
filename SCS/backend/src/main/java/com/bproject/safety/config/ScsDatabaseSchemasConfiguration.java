package com.bproject.safety.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

/** 将 Spring 配置项 {@code app.db.legacy-schema} / {@code app.db.interlock-schema} 绑定至 {@link ScsDatabaseSchemas}。 */
@Configuration
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ScsDatabaseSchemasConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ScsDatabaseSchemasConfiguration.class);

    public ScsDatabaseSchemasConfiguration(
            @Value("${app.db.legacy-schema:safety}") String legacySchema,
            @Value("${app.db.interlock-schema:safety_interlock}") String interlockSchema) {
        ScsDatabaseSchemas.configure(legacySchema, interlockSchema);
        log.info("SCS database schemas configured: legacy={}, interlock={}",
                ScsDatabaseSchemas.legacy(), ScsDatabaseSchemas.interlock());
    }
}
