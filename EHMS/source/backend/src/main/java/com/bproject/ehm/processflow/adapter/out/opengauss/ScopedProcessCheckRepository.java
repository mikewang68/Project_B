package com.bproject.ehm.processflow.adapter.out.opengauss;

import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import com.bproject.ehm.processflow.ports.ProcessCheckRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;

@Repository
@Profile("server")
@ConditionalOnProperty(name = "ehm.process-check.enabled", havingValue = "true")
public class ScopedProcessCheckRepository implements ProcessCheckRepository {
    private static final String TYPE = "process-check-result";
    private final OpenGaussJsonStore store;

    public ScopedProcessCheckRepository(OpenGaussJsonStore store) {
        this.store = store;
    }

    public Optional<Stored> find(String key) {
        return store.find(TYPE, key, Stored.class);
    }

    public List<Stored> recent(String prefix, int limit) {
        return store.findRecentByIdPrefix(TYPE, prefix, limit, Stored.class);
    }

    public void append(String key, Stored result) {
        store.saveVersioned(TYPE, key, result, 0L);
    }
}
