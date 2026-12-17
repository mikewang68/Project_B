package com.bproject.safety.module.interlock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;

final class PsmsPilotProtocol {
    static final String PROFILE = "psms-simulation & !server";
    static final String PROJECT = "PROJECT_B";
    static final String REGION = "SHEN_TIE";
    static final String SITE = "SITE-ZSB-01";
    static final String ZONE = "REBAR_HANDOVER";
    static final String FENCE = "FENCE-REBAR-HANDOVER";
    static final String DOOR = "SIM-STEEL-DOOR-07";
    static final String DEVICE = "SIM-BRIDGE-07";
    static final String CRANE = "EQ-CRANE-02";
    static final String HANDOVER_POSITION = "BAY-07";
    static final String PSMS = "svc-psms-dev";
    static final String FACILITY = "svc-psms-facility-sim";
    static final String EXECUTOR = "svc-psms-bridge-sim";
    static final String SCS = "svc-scs-dev";
    static final String EHMS = "svc-ehms-dev";
    static final String DTS = "svc-dts-dev";
    static final String ISSUER = "scs-psms-simulation";
    static final String PROCESS = "steel-rail-v1";
    static final String STEP = "G-06";
    static final String ACTION = "CROSS_DOOR";
    static final String RULE = "steel-door-simulation-v1";
    static final String PARAMETERS = "steel-door-simulation-v1";
    static final String DOOR_SIGNAL = "door.open_limit";
    static final String CLEAR_SIGNAL = "zone.clear";
    static final String STOPPED_SIGNAL = "bridge.stopped";
    static final List<String> CONTINUOUS = List.of("DOOR_OPEN_LIMIT", "ZONE_CLEAR");

    private PsmsPilotProtocol() {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record TaskInput(@Size(max = 128) String taskId, @Positive int taskRevision,
                     @NotBlank String processVersion, @NotBlank String stepId,
                     @NotEmpty List<@NotBlank String> deviceIds, String bayId, String spanCode, String locationCode,
                     @Valid @NotNull ZoneSignal zoneStateSignal) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record ZoneSignal(@NotBlank @Size(max = 128) String signalId, @NotBlank String zoneId,
                      @NotNull ZoneOperation operation, @NotNull Instant requestedAt) {}

    enum ZoneOperation { ENABLE, DISABLE }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record PermitInput(@NotBlank @Size(max = 128) String requestId, @Size(max = 128) String sourceId,
                       @NotBlank @Size(max = 128) String taskId, @Positive int taskRevision,
                       @NotBlank String processVersion, @NotBlank String stepId,
                       @NotBlank @Size(max = 128) String actionInstanceId, @NotBlank String requestedAction,
                       @NotEmpty List<@NotBlank String> deviceIds, String sourceZoneId, String targetZoneId,
                       List<@NotBlank String> routeOrDoorIds, List<@NotBlank String> predecessorReceiptIds,
                       @NotNull Instant requestedTime) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record AckInput(@NotBlank @Size(max = 128) String messageId, @NotBlank @Size(max = 128) String taskId,
                    @NotBlank @Size(max = 128) String permitId, @Positive int permitRevision,
                    @NotNull AckType ackType, @NotNull Instant receivedAt) {}

    enum AckType { RECEIVED, ACCEPTED, REJECTED, RECONCILED }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record ReconcileInput(@NotBlank @Size(max = 128) String requestId, @NotBlank @Size(max = 128) String taskId,
                          @Positive int taskRevision, @NotBlank @Size(max = 128) String actionInstanceId,
                          @NotNull CheckType checkType, @Size(max = 128) String permitId,
                          @Positive Integer permitRevision, @Size(max = 128) String assessmentId) {}

    enum CheckType { EXCEPTION_CHECK, RESUME_CHECK }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record FactsInput(@NotEmpty @Size(max = 32) List<@NotNull @Valid FactInput> events) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record FactInput(@NotBlank @Size(max = 128) String eventId, @NotBlank String siteId,
                     @NotBlank String sourceId, @NotBlank String streamId,
                     @NotBlank @Size(max = 128) String sourceSessionId, @Positive long seq,
                     @NotBlank String objectId, @NotBlank String signalKey,
                     @NotNull Instant tsEvent, @NotNull Quality qualityCode,
                     boolean cached, boolean simulated, FactType factType, @NotNull JsonNode value) {}

    enum FactType { MEASURED, COMMAND_ONLY }
    enum Quality { GOOD, UNCERTAIN, BAD, STALE }
}
