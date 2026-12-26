package com.bproject.ehm.samples.application;

import com.bproject.ehm.monitoring.ports.TelemetrySeriesPort.TelemetrySample;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SampleTelemetryAdapterTest {
    @Test void identifiesOnlyLegacyFixedSampleHistoryWithoutRewritingRows() {
        var db = mock(OpenGaussJsonStore.class);
        var adapter = new SampleTelemetryAdapter(db,true);
        var from = Instant.parse("2026-12-12T00:00:00Z");
        var to = from.plusSeconds(300);
        for (var device : List.of("SAMPLE-GT-01","SAMPLE-OTHER","CAT-P01-01")) {
            var code = device+"-VIB";
            var legacy = new TelemetrySample(code,device,"振动","mm/s",3.2,"SYNTHETIC_GOOD",from,from);
            var other = new TelemetrySample(code,device,"振动","mm/s",3.1,"GOOD",to,to);
            when(db.recent("sample-telemetry","pointCode",code,"sourceTimestamp",from,to,600,TelemetrySample.class))
                    .thenReturn(List.of(other,legacy));
            var rows = adapter.history(code,from,to,600);
            assertEquals(device.equals("SAMPLE-GT-01"),rows.get(0).simulated());
            assertFalse(legacy.simulated());
            assertSame(other,rows.get(1));
        }
    }
}
