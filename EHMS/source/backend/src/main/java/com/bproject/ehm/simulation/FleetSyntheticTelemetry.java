package com.bproject.ehm.simulation;

import com.bproject.ehm.asset.domain.model.MeasurementPoint;
import com.bproject.ehm.monitoring.adapter.out.opengemini.OpenGeminiTelemetryAdapter;
import com.bproject.ehm.monitoring.ports.TelemetrySeriesPort;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.stereotype.Component;
import java.time.Instant;
import java.util.List;

/** Synthetic history is selected only for the exact authorized simulation points. */
@Component @Primary @Profile("server")
@ConditionalOnProperty(name="ehm.fleet-simulation.enabled",havingValue="true")
public class FleetSyntheticTelemetry implements TelemetrySeriesPort {
    private final OpenGeminiTelemetryAdapter physical;
    private final OpenGaussJsonStore store;
    private final FleetSyntheticData data;
    public FleetSyntheticTelemetry(OpenGeminiTelemetryAdapter physical,OpenGaussJsonStore store,FleetSyntheticData data){
        this.physical=physical;this.store=store;this.data=data;
    }
    @Override public void write(TelemetrySample sample){physical.write(sample);}
    @Override public void ping(){physical.ping();}
    @Override public List<TelemetrySample> history(String code,Instant from,Instant to,int limit){
        var p=store.find("measurement-point",code,MeasurementPoint.class).orElse(null);
        if(p!=null&&FleetSyntheticData.simulatedPoint(p))return data.history(p,from,to,limit);
        return physical.history(code,from,to,limit);
    }
    public List<TelemetrySample> syntheticHistory(String code,Instant from,Instant to,int limit){
        var p=store.find("measurement-point",code,MeasurementPoint.class).orElse(null);
        return p!=null&&FleetSyntheticData.simulatedPoint(p)?data.history(p,from,to,limit):List.of();
    }
}
