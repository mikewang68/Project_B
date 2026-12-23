package com.bproject.safety.module.interlock;

import static com.bproject.safety.module.interlock.PsmsPilotProtocol.*;

import com.bproject.safety.config.JwtVerifier;
import com.bproject.safety.infrastructure.database.InterlockMigration;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

@Configuration(proxyBeanMethods = false)
@Profile(PROFILE)
class PsmsPilotConfiguration {
    @Bean
    JwtVerifier psmsPilotJwt(@Value("${app.interlock.psms-simulation.jwt-secret}") String secret, ObjectMapper mapper) {
        return new JwtVerifier(secret, ISSUER, 0, mapper, Set.of("HS256"), null, null);
    }

    @Bean
    PsmsPilotStore psmsPilotStore(DataSource dataSource, ObjectMapper mapper,
                                @Value("${server.address}") String listenAddress) throws IOException {
        if (!"127.0.0.1".equals(listenAddress) || !(dataSource instanceof HikariDataSource hikari)
                || hikari.getJdbcUrl() == null
                || !hikari.getJdbcUrl().matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]{1,5}/scs_psms_sim(?:_[a-z0-9_]+)?")) {
            throw new IllegalStateException("工艺仿真须绑定 127.0.0.1 并使用独立的本机 scs_psms_sim 数据库");
        }
        InterlockMigration.apply(dataSource);
        PsmsPilotStore store = new PsmsPilotStore(dataSource, mapper);
        store.transaction(() -> {
            boolean seeded = Boolean.TRUE.equals(store.db.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM process_template WHERE site_id = ? AND process_code = 'PSMS_STEEL_RAIL_SIM')
                    """, Boolean.class, SITE));
            if (!seeded) {
                var seed = new ResourceDatabasePopulator(new ClassPathResource("db/interlock/psms-simulation.sql"));
                seed.execute(dataSource);
            }
            new ResourceDatabasePopulator(new ClassPathResource("db/interlock/psms-simulation-feedback.sql"))
                    .execute(dataSource);
            return null;
        });
        return store;
    }

    @Bean
    PsmsPilotOutbox psmsPilotOutbox(PsmsPilotStore store, Clock clock, JwtVerifier psmsPilotJwt,
                                  @Value("${app.interlock.psms-simulation.callback-base-url}") URI base,
                                  @Value("${app.interlock.psms-simulation.callback-token}") String callbackToken) {
        loopbackOrigin(base);
        var claims = psmsPilotJwt.verify(callbackToken);
        if (!SCS.equals(claims.path("sub").asText()) || !PsmsPilotController.audience(claims, "psms")) {
            throw new IllegalStateException("工艺仿真回调令牌的主体或受众不匹配");
        }
        return new PsmsPilotOutbox(store, clock, base.resolve("/api/integrations/scs/permit-revocations"), callbackToken);
    }

    static URI loopbackOrigin(URI base) {
        if (!"http".equals(base.getScheme()) || !"127.0.0.1".equals(base.getHost()) || base.getPort() < 1
                || base.getUserInfo() != null || base.getQuery() != null || base.getFragment() != null
                || !(base.getPath().isEmpty() || base.getPath().equals("/"))) {
            throw new IllegalStateException("联锁仿真须使用 127.0.0.1 的本机地址");
        }
        return URI.create("http://127.0.0.1:" + base.getPort());
    }

    @Bean
    PilotWmsClient pilotWmsClient(ObjectMapper mapper, JwtVerifier psmsPilotJwt,
                                  @Value("${app.interlock.psms-simulation.wms-base-url:}") String base,
                                  @Value("${app.interlock.psms-simulation.wms-token:}") String token) {
        if (base.isBlank() && token.isBlank()) return new PilotWmsClient(null, null, mapper);
        if (base.isBlank() || token.isBlank()) throw new IllegalStateException("仓储仿真需要同时配置地址和服务令牌");
        var claims = psmsPilotJwt.verify(token);
        if (!SCS.equals(claims.path("sub").asText()) || !PsmsPilotController.audience(claims, "wms")) {
            throw new IllegalStateException("仓储仿真令牌的主体或受众不匹配");
        }
        return new PilotWmsClient(loopbackOrigin(URI.create(base)), token, mapper);
    }

    @Bean
    PsmsPermitService psmsPermitService(PsmsPilotStore store, PsmsPilotOutbox outbox, PilotWmsClient wms, Clock clock) {
        return new PsmsPermitService(store, outbox, wms, clock);
    }

    @Bean
    PilotWorkChains pilotWorkChains(ObjectMapper mapper, PilotWmsClient wms, PsmsPilotStore store,
                                    @Value("${app.interlock.psms-simulation.chain-runner:}") String runner,
                                    @Value("${app.interlock.psms-simulation.python:python}") String python) {
        return new PilotWorkChains(mapper, wms, store, runner, python);
    }
}
