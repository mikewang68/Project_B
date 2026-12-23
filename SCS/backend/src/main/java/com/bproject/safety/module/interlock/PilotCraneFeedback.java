package com.bproject.safety.module.interlock;

import static com.bproject.safety.module.interlock.PsmsPilotProtocol.*;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.JwtVerifier;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile(PROFILE)
class PilotCraneFeedback {
    static final String PERMISSION = "safety:interlock-feedback:read";
    private static final String SIGNAL_PREFIX = "crane.state.";
    private static final List<String> HARD = List.of("estop_active", "protection_ok", "movement_inhibited", "travel_limit_ok",
            "hoist_limit_ok", "anti_collision_ok");
    private static final List<String> GENERAL = List.of("mode", "ready", "brake_engaged", "stopped");
    private static final Set<String> MODES = Set.of("AUTO", "MANUAL", "MAINTENANCE");

    private final PsmsPilotStore store;
    private final JwtVerifier verifier;
    private final Clock clock;

    PilotCraneFeedback(PsmsPilotStore store, JwtVerifier psmsPilotJwt, Clock clock) {
        this.store = store;
        this.verifier = psmsPilotJwt;
        this.clock = clock;
    }

    static boolean supported(String signalKey) {
        if (!signalKey.startsWith(SIGNAL_PREFIX)) return false;
        String field = signalKey.substring(SIGNAL_PREFIX.length());
        return HARD.contains(field) || GENERAL.contains(field);
    }

    static boolean validValue(FactInput event) {
        if (event.factType() == FactType.COMMAND_ONLY && event.value().isNull()) return true;
        if (event.signalKey().equals(SIGNAL_PREFIX + "mode")) {
            return event.value().isTextual() && MODES.contains(event.value().asText());
        }
        return event.value().isBoolean();
    }

    @GetMapping("/api/v1/safety/interlock-feedback")
    ObjectNode feedback(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                        @RequestParam("project_id") String project, @RequestParam("region_id") String region,
                        @RequestParam("site_id") String site, @RequestParam("zone_id") String zone,
                        @RequestParam("asset_id") String asset,
                        @RequestParam(value = "task_id", required = false) String taskId,
                        @RequestParam(value = "work_position_id", required = false) String workPosition,
                        @RequestParam(value = "signal_keys", required = false) String signalKeys) {
        JsonNode claims = PsmsPilotController.authorize(verifier, auth, EHMS);
        boolean permitted = false;
        for (JsonNode permission : claims.path("permissions")) {
            if (PERMISSION.equals(permission.textValue())) permitted = true;
        }
        if (!permitted || !CRANE.equals(asset)) throw PsmsPermitService.forbidden();
        PsmsPilotController.verifyScope(project, region, site, zone);
        if (workPosition != null && !HANDOVER_POSITION.equals(workPosition)) throw PsmsPermitService.forbidden();
        if (taskId != null && (taskId.isBlank() || taskId.length() > 128)) {
            throw ApiException.badRequest("工单编号长度超出允许范围");
        }
        List<String> fields = signalKeys == null
                ? java.util.stream.Stream.concat(HARD.stream(), GENERAL.stream()).toList()
                : Arrays.stream(signalKeys.split(",", -1)).map(String::trim)
                    .map(key -> key.startsWith(SIGNAL_PREFIX) ? key.substring(SIGNAL_PREFIX.length()) : key).distinct().toList();
        for (String field : fields) {
            if (!supported(SIGNAL_PREFIX + field)) throw ApiException.badRequest("反馈点位不在首联清单内");
        }
        return store.transaction(() -> {
            ObjectNode response = PsmsPermitService.scope().put("asset_id", asset);
            if (taskId != null) {
                var task = store.currentTask(taskId).filter(binding -> ZONE.equals(
                        binding.body().path("zone_state_signal").path("zone_id").textValue()))
                        .orElseThrow(PsmsPermitService::forbidden);
                response.put("task_id", task.id()).put("task_revision", task.revision());
            }
            if (taskId != null || workPosition != null) response.put("work_position_id", HANDOVER_POSITION);
            Instant now = clock.instant();
            List<ObjectNode> observed = fields.stream().map(field -> sample(field, now)).toList();
            response.set("signals", store.json(observed));
            response.put("overall_feedback_status", observed.stream().anyMatch(sample -> sample.path("quality_code").asText().equals("GOOD"))
                    ? "AVAILABLE" : "UNAVAILABLE");
            return response;
        });
    }

    private ObjectNode sample(String field, Instant now) {
        String key = SIGNAL_PREFIX + field;
        ObjectNode result = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("signal_key", key);
        result.putNull("value");
        var fact = store.newestFact(key).orElse(null);
        if (fact == null) return quality(result, "UNCERTAIN", "SIGNAL_MISSING");
        result.put("fact_type", fact.factType().name()).put("ts_event", PsmsPermitService.time(fact.sourceTime()))
                .put("ts_ingest", PsmsPermitService.time(fact.ingestTime())).put("evidence_ref", fact.eventId());
        if (fact.factType() == FactType.COMMAND_ONLY) return quality(result, "UNCERTAIN", "COMMAND_WITHOUT_PHYSICAL_FEEDBACK");
        if (fact.sourceTime().isAfter(now)) return quality(result, "UNCERTAIN", "SOURCE_CLOCK_AHEAD");
        if (fact.quality().equals("BAD")) return quality(result, "BAD", "SIGNAL_CONFLICT");
        if (fact.quality().equals("UNCERTAIN")) return quality(result, "UNCERTAIN", "SIGNAL_UNCERTAIN");
        if (now.isAfter(fact.sourceTime().plusMillis(3_000))) {
            if (HARD.contains(field)) return quality(result, "STALE", "HARD_SIGNAL_EXPIRED_GT_3000MS");
            if (now.isAfter(fact.sourceTime().plusMillis(5_000))) return quality(result, "STALE", "SOURCE_EXPIRED_GT_5000MS");
            result.set("value", fact.value());
            return quality(result, "STALE", "SOURCE_STALE_GT_3000MS");
        }
        if (fact.quality().equals("STALE")) return quality(result, "STALE", "SOURCE_STALE");
        result.set("value", fact.value());
        return quality(result, "GOOD", null);
    }

    private static ObjectNode quality(ObjectNode sample, String quality, String reason) {
        return sample.put("quality_code", quality).put("reason", reason);
    }
}
