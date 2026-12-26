package com.bproject.ehm.processflow;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import static com.bproject.ehm.processflow.ports.ProcessPeerPorts.*;
import static org.junit.jupiter.api.Assertions.*;

class ProcessPeerPortsTest {
    private static final SiteScope SCOPE = new SiteScope("P", "R", "SITE", "ZONE");
    private static final Instant SAMPLE = Instant.parse("2026-12-17T00:00:00Z");

    @Test void railIntakeMayNotCarryTankerTripOrLoadedQuantity() {
        assertThrows(IllegalArgumentException.class, () ->
                new SiloQuery(SCOPE, "T1", "S1", PowderOperation.RAIL_TO_SILO, "TRIP1"));
        assertThrows(IllegalArgumentException.class, () ->
                new SiloQuery(SCOPE, "T1", "S1", PowderOperation.TANKER_LOADING, null));
        var query = new SiloQuery(SCOPE, "T1", "S1", PowderOperation.RAIL_TO_SILO, null);
        var quantity = new Fact<>(BigDecimal.ZERO, Quality.GOOD, "WMS", SAMPLE, SAMPLE.plusSeconds(5), "E1", false);
        assertThrows(IllegalArgumentException.class, () -> new SiloFacts(query, null, Optional.of(quantity)));
        assertTrue(new SiloFacts(query, null, Optional.empty()).loadedQuantityKg().isEmpty());
    }

    @Test void commandOnlySimulatedAndExpiredFactsAreNotPhysicalFeedback() {
        var current = new Fact<>("true", Quality.GOOD, "SCS", SAMPLE, SAMPLE.plusSeconds(3), "E1", false);
        var simulated = new Fact<>("true", Quality.GOOD, "SCS", SAMPLE, SAMPLE.plusSeconds(3), "E2", true);
        var stale = new Fact<>("true", Quality.STALE, "SCS", SAMPLE, SAMPLE.plusSeconds(3), "E3", false);
        assertTrue(new InterlockSignal("stopped", PhysicalOrigin.PHYSICAL_FEEDBACK, current).isCurrentPhysicalEvidence(SAMPLE));
        assertFalse(new InterlockSignal("stopped", PhysicalOrigin.COMMAND_ONLY, current).isCurrentPhysicalEvidence(SAMPLE));
        assertFalse(new InterlockSignal("stopped", PhysicalOrigin.PHYSICAL_FEEDBACK, simulated).isCurrentPhysicalEvidence(SAMPLE));
        assertFalse(new InterlockSignal("stopped", PhysicalOrigin.PHYSICAL_FEEDBACK, stale).isCurrentPhysicalEvidence(SAMPLE));
        assertFalse(new InterlockSignal("stopped", PhysicalOrigin.PHYSICAL_FEEDBACK, current).isCurrentPhysicalEvidence(SAMPLE.plusSeconds(3)));
    }
}
