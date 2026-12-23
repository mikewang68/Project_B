package com.bproject.safety;

import com.bproject.safety.infrastructure.database.InterlockMigration;
import java.io.IOException;
import java.util.Arrays;
import javax.sql.DataSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;

/** SCS 服务和离线数据库迁移共用发布包及数据源配置。 */
@SpringBootApplication
public class SafetyApplication {
    public static void main(String[] args) throws IOException {
        if (Arrays.asList(args).contains("--migrate-interlock")) {
            try (var context = new SpringApplicationBuilder(DataSourceAutoConfiguration.class)
                    .web(WebApplicationType.NONE).run(args)) {
                String schema = context.getEnvironment().getProperty(
                        "app.db.interlock-schema",
                        com.bproject.safety.config.ScsDatabaseSchemas.DEFAULT_INTERLOCK_SCHEMA);
                InterlockMigration.apply(context.getBean(DataSource.class), schema);
            }
            return;
        }
        SpringApplication.run(SafetyApplication.class, args);
    }
}
