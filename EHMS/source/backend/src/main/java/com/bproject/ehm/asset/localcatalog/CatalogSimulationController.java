package com.bproject.ehm.asset.localcatalog;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.time.Duration;
import java.util.List;
import com.bproject.ehm.monitoring.ports.TelemetrySeriesPort.TelemetrySample;
import com.bproject.ehm.shared.error.ValidationException;

@RestController
@Profile("server & simulation-local")
@ConditionalOnProperty(name="ehm.local-equipment-catalog.enabled",havingValue="true")
public class CatalogSimulationController {
    private final CatalogSimulation simulation;
    public CatalogSimulationController(CatalogSimulation simulation){this.simulation=simulation;}

    @GetMapping("/api/ehm/v1/data-quality/catalog-board")
    public java.util.Map<String,CatalogSimulation.Tick> board(){return simulation.board();}

    @GetMapping("/api/ehm/v1/data-quality/catalog-preview")
    public CatalogSimulation.Preview preview(@RequestParam String assetCode){
        return simulation.preview(assetCode);
    }

    @GetMapping("/api/ehm/v1/telemetry/points/{pointCode}/catalog-samples")
    public List<TelemetrySample> history(@PathVariable String pointCode,@RequestParam Instant from,
                                         @RequestParam Instant to,@RequestParam(defaultValue="500") int limit){
        if(!pointCode.startsWith("CAT-")||!from.isBefore(to)||Duration.between(from,to).compareTo(Duration.ofDays(90))>0
                ||limit<1||limit>2000)throw new ValidationException("请选择清单测点、90天内的时间窗及1至2000条记录");
        return simulation.history(pointCode,from,to,limit);
    }
}
