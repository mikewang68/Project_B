package com.bproject.ehm.processflow.ports;

import com.bproject.ehm.processflow.application.ProcessCheck;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Internal integration seams, not peer wire DTOs. Intentionally no Spring beans, HTTP client,
 * message handler, scheduler or controller. Adapter routes, identity and mapping must be agreed
 * with each owner before activation. A returned fact is never permission to work or to reset.
 */
public final class ProcessPeerPorts {
    private ProcessPeerPorts() {}

    public static final String PROCESS_ACTUALS = "X-E-RCP/GYE064";
    public static final String WAREHOUSE_SILO = "X-E-SILO/WMS-EX14";
    public static final String INTERLOCK_FEEDBACK = "X-E-SAFE/API_SCS_EX_ILK_SHARE";
    public static final String EQUIPMENT_AVAILABILITY = "X-E-AVL/GYE032/WMS-EX07";

    /** Authorization is resolved by the adapter, not inferred from these incoming identifiers. */
    public record SiteScope(String projectId, String regionId, String siteId, String zoneId) {
        public SiteScope {
            requireId(projectId); requireId(regionId); requireId(siteId); requireId(zoneId);
        }
    }

    public record MessageRef(String sourceSystem, String protocolVersion, String eventId, String idempotencyKey,
                             Instant sourceTime, Instant receivedAt) {
        public MessageRef {
            requireId(sourceSystem); requireId(protocolVersion); requireId(eventId); requireId(idempotencyKey);
            Objects.requireNonNull(sourceTime); Objects.requireNonNull(receivedAt);
        }
    }

    public enum Quality { GOOD, STALE, MISSING, UNCERTAIN, CONFLICT, INVALID }
    public enum PhysicalOrigin { PHYSICAL_FEEDBACK, COMMAND_ONLY, UNKNOWN }

    /** A traceable fact keeps quality, source time and validity independent of its value. */
    public record Fact<T>(T value, Quality quality, String source, Instant sourceTime, Instant validUntil,
                          String evidenceRef, boolean simulated) {
        public Fact { Objects.requireNonNull(quality); requireId(source); }
        public boolean isCurrent(Instant now) {
            return quality == Quality.GOOD && value != null && sourceTime != null && validUntil != null
                    && !now.isBefore(sourceTime) && validUntil.isAfter(now);
        }
    }

    public record ProcessTaskActual(SiteScope scope, MessageRef message, String taskRef, ProcessCheck.Line line,
                                    ProcessCheck.Node node, List<String> assetCodes, Instant occurredAt) {
        public ProcessTaskActual {
            Objects.requireNonNull(scope); Objects.requireNonNull(message); requireId(taskRef);
            Objects.requireNonNull(line); Objects.requireNonNull(node); assetCodes = List.copyOf(assetCodes);
        }
    }
    public record DeviceCheckReceipt(SiteScope scope, String taskRef, String requestEventId, String resultId,
                                     ProcessCheck.Status status, List<String> evidenceRefs, Instant recordedAt) {
        public DeviceCheckReceipt { evidenceRefs = List.copyOf(evidenceRefs); }
        public boolean advisoryOnly() { return true; }
    }
    public interface ProcessActualsInbound { DeviceCheckReceipt observe(ProcessTaskActual actual); }
    public interface ProcessReceiptOutbound { void deliver(DeviceCheckReceipt receipt); }

    public enum PowderOperation { RAIL_TO_SILO, TANKER_LOADING }
    public record SiloQuery(SiteScope scope, String taskRef, String siloCode, PowderOperation operation,
                            String tankerTripRef) {
        public SiloQuery {
            Objects.requireNonNull(scope); requireId(taskRef); requireId(siloCode); Objects.requireNonNull(operation);
            if (operation == PowderOperation.TANKER_LOADING) requireId(tankerTripRef);
            else if (tankerTripRef != null) throw new IllegalArgumentException("Rail intake has no tanker trip");
        }
    }
    /** Loaded mass is WMS's read-only cumulative per-trip fact in kg; absent for rail intake. */
    public record SiloFacts(SiloQuery query, Fact<String> siloCondition, Optional<Fact<BigDecimal>> loadedQuantityKg) {
        public SiloFacts {
            Objects.requireNonNull(query); Objects.requireNonNull(loadedQuantityKg);
            if (query.operation() == PowderOperation.RAIL_TO_SILO && loadedQuantityKg.isPresent())
                throw new IllegalArgumentException("Rail intake cannot include loaded truck mass");
        }
    }
    public interface WarehouseSiloRead { SiloFacts lookup(SiloQuery query); }

    public record InterlockQuery(SiteScope scope, String assetCode) {
        public InterlockQuery { Objects.requireNonNull(scope); requireId(assetCode); }
    }
    public record InterlockSignal(String signalCode, PhysicalOrigin origin, Fact<String> fact) {
        public InterlockSignal { requireId(signalCode); Objects.requireNonNull(origin); Objects.requireNonNull(fact); }
        public boolean isCurrentPhysicalEvidence(Instant now) {
            return origin == PhysicalOrigin.PHYSICAL_FEEDBACK && !fact.simulated() && fact.isCurrent(now);
        }
    }
    public interface SafetyFeedbackRead { List<InterlockSignal> read(InterlockQuery query); }

    /** Signals stay separate. In particular healthy/online cannot stand in for occupancy or clearance. */
    public record EquipmentAvailability(SiteScope scope, String assetCode, Fact<String> online, Fact<String> fault,
                                        Fact<String> maintenance, Fact<String> occupancy) {
        public boolean advisoryOnly() { return true; }
    }
    /** Intended initial consumers: process and WMS. No reverse SCS endpoint. */
    public interface EquipmentAvailabilityRead { EquipmentAvailability read(SiteScope scope, String assetCode); }

    private static void requireId(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("A reference identifier is required");
    }
}
