package com.bproject.ehm.asset.ports;

import com.bproject.ehm.asset.domain.model.MeasurementPoint;
import com.bproject.ehm.shared.page.PageQuery;
import com.bproject.ehm.shared.page.PageResult;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public interface MeasurementPointRepository {
    PageResult<MeasurementPoint> catalog(PageQuery page);

    default List<MeasurementPoint> findEnabledForMetric(Set<String> assets, String metric) {
        if (assets.isEmpty()) return List.of();
        var results = new java.util.ArrayList<MeasurementPoint>();
        int index = 0;
        PageResult<MeasurementPoint> batch;
        do {
            batch = catalog(new PageQuery(index++, 200));
            batch.content().stream().filter(p -> p.enabled() && !p.archived() && metric.equals(p.metric())
                    && assets.contains(p.assetCode())).forEach(results::add);
        } while (index < batch.totalPages());
        return List.copyOf(results);
    }

    PageResult<MeasurementPoint> findActiveByAssetCode(String assetCode, PageQuery page, String keyword);

    List<MeasurementPoint> findActiveByCodes(Collection<String> codes);

    List<String> findActiveCodesByAssetCode(String assetCode);

    List<String> findEnabledCodesByAssetCode(String assetCode);

    Optional<MeasurementPoint> findByCode(String code);

    boolean existsByCode(String code);

    MeasurementPoint save(MeasurementPoint point);

    long countActiveByAssetCode(String assetCode);

    long countEnabledByAssetCode(String assetCode);

    long countActiveByComponentCode(String componentCode);
}
