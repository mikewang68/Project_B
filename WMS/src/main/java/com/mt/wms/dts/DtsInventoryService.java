package com.mt.wms.dts;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class DtsInventoryService {
    private final DtsInventoryRepository repository;
    private final DtsIntegrationSettings settings;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public DtsInventoryService(DtsInventoryRepository repository, DtsIntegrationSettings settings) {
        this(repository, settings, Clock.systemUTC());
    }

    DtsInventoryService(DtsInventoryRepository repository, DtsIntegrationSettings settings, Clock clock) {
        this.repository = repository;
        this.settings = settings;
        this.clock = clock;
    }

    public List<DtsInventoryModels.DtsBalanceItem> balances(String projectId, String regionId,
                                                            List<String> locationCodes, boolean includeZero) {
        Instant now = clock.instant();
        return repository.queryBalances(projectId, regionId, settings.warehouseCode(), locationCodes, includeZero)
                .stream()
                .map(row -> DtsInventoryModels.fromRow(row, projectId, regionId, now))
                .toList();
    }
}
