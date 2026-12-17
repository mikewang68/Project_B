package com.bproject.safety.module.interlock;

import static com.bproject.safety.module.interlock.PsmsPilotProtocol.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.bproject.safety.config.JwtVerifier;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.profiles.active=psms-simulation")
@EnabledIfEnvironmentVariable(named = "SCS_PSMS_SIM_DB_URL", matches = ".+")
class PsmsPermitFlowIntegrationTest {
    private static final String API = "/api/v1/safety";
    private static final String SCOPE_QUERY = "?project_id=PROJECT_B&region_id=SHEN_TIE&site_id=SITE-ZSB-01&zone_id=REBAR_HANDOVER";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SECRET = UUID.randomUUID().toString() + UUID.randomUUID();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final AtomicLong SEQ = new AtomicLong(System.currentTimeMillis() * 1_000);
    private static final String SESSION = UUID.randomUUID().toString();
    private static S1Callback callback;

    @LocalServerPort int port;
    @Autowired PilotClock clock;
    @Autowired PsmsPilotStore store;

    @DynamicPropertySource
    static void setupReceiver(DynamicPropertyRegistry properties) {
        callback = new S1Callback();
        properties.add("app.interlock.psms-simulation.jwt-secret", () -> SECRET);
        properties.add("app.interlock.psms-simulation.callback-base-url", callback::baseUrl);
        properties.add("app.interlock.psms-simulation.callback-token", () -> jwt(SCS, "psms"));
        properties.add("app.interlock.psms-simulation.wms-base-url", callback::baseUrl);
        properties.add("app.interlock.psms-simulation.wms-token", () -> jwt(SCS, "wms"));
    }

    @AfterAll
    static void stopReceiver() {
        if (callback != null) callback.server.stop(0);
    }

    @BeforeEach
    void beginAfterExistingFacts() {
        callback.wmsClock.set(clock);
        Instant latest = store.transaction(() -> store.db.queryForObject("""
                SELECT max(ts_event) AS latest FROM fact_inbox WHERE site_id = ? AND source_id = ?
                """, (rs, row) -> PsmsPilotStore.instant(rs, "latest"), SITE, FACILITY));
        if (latest != null && latest.isAfter(clock.instant())) clock.moveTo(latest);
        clock.advance(12);
    }

    @Test
    void steelTaskCoversStaleDecisionIssueIntrusionWithdrawalAndBusinessReceipt() throws Exception {
        String taskId = "WO-STEEL-SIM-" + UUID.randomUUID();
        String taskPath = "/tasks/" + taskId;
        ObjectNode taskBody = task(taskId, 1);
        ObjectNode malformed = taskBody.deepCopy();
        ((ObjectNode) malformed.path("zone_state_signal")).put("operation", 0);
        exchange("PUT", taskPath, PSMS, malformed, 400);
        JsonNode registered = exchange("PUT", taskPath, PSMS, taskBody, 200);
        assertThat(registered.path("zone_state_signal").path("state").asText()).isEqualTo("ACTIVE");
        assertThat(exchange("PUT", taskPath, PSMS, taskBody, 200)).isEqualTo(registered);
        assertThat(exchange("GET", taskPath + "/timeline" + SCOPE_QUERY.replace(REGION, "XIZANG_TIE"),
                PSMS, null, 403).path("code").asText()).isEqualTo("FORBIDDEN_ZONE_SCOPE");
        exchange("PUT", taskPath, FACILITY, taskBody, 403);
        exchange("PUT", taskPath, null, taskBody, 401);
        String action = registered.path("action_instance_id").asText();

        report(clock.instant().minusSeconds(4), true, clock.instant(), true);
        ObjectNode staleRequest = request(taskId, 1, action);
        JsonNode stale = exchange("POST", "/permit-requests", PSMS, staleRequest, 200);
        assertThat(stale.path("decision").asText()).isEqualTo("UNKNOWN");
        assertThat(stale.path("permit_id").isNull()).isTrue();
        assertThat(stale.path("blocking_reasons")).isEqualTo(JSON.createArrayNode().add("SIGNAL_STALE"));
        ObjectNode changed = staleRequest.deepCopy().put("requested_time", PsmsPermitService.time(clock.instant().minusSeconds(1)));
        exchange("POST", "/permit-requests", PSMS, changed, 409);

        ObjectNode cachedDoor = fact(DOOR_SIGNAL, DOOR, clock.instant(), true).put("cached", true);
        assertThat(exchange("POST", "/facts/batch", FACILITY, facts(cachedDoor), 200)
                .path("results").get(0).path("status").asText()).isEqualTo("QUARANTINED");
        assertThat(exchange("POST", "/permit-requests", PSMS, request(taskId, 1, action), 200)
                .path("decision").asText()).isEqualTo("UNKNOWN");

        report(clock.instant(), false, clock.instant(), true);
        assertThat(exchange("POST", "/permit-requests", PSMS, request(taskId, 1, action), 200)
                .path("decision").asText()).isEqualTo("HOLD");
        report(clock.instant(), true, clock.instant(), true);
        ObjectNode request = request(taskId, 1, action);
        HttpRequest submission = httpRequest("POST", "/permit-requests", PSMS, request);
        var first = HTTP.sendAsync(submission, HttpResponse.BodyHandlers.ofString());
        var second = HTTP.sendAsync(submission, HttpResponse.BodyHandlers.ofString());
        CompletableFuture.allOf(first, second).join();
        JsonNode issued = response(first.join(), 200);
        assertThat(response(second.join(), 200)).isEqualTo(issued);
        assertThat(issued.path("decision").asText()).isEqualTo("PASS");
        assertThat(issued.path("permit_state").asText()).isEqualTo("ISSUED");
        String permit = issued.path("permit_id").asText();
        String permitPath = "/permits/" + permit + SCOPE_QUERY;
        ObjectNode issueAck = ack(taskId, permit, 1, issued.path("issue_message_id").asText());
        exchange("POST", "/acknowledgements", PSMS, issueAck, 200);
        assertThat(exchange("GET", permitPath, PSMS, null, 200).path("recipient_ack_status").path("issue").asText())
                .isEqualTo("RECEIVED");

        report(clock.instant(), true, clock.instant(), false);
        JsonNode revoked = exchange("GET", permitPath, PSMS, null, 200);
        assertThat(revoked.path("permit_state").asText()).isEqualTo("REVOKED");
        assertThat(revoked.path("permit_revision").asInt()).isEqualTo(2);
        assertThat(revoked.path("blocking_reasons")).isEqualTo(JSON.createArrayNode().add("ZONE_OCCUPIED"));
        ObjectNode review = review(taskId, 1, action, permit).put("check_type", "EXCEPTION_CHECK");
        JsonNode exception = exchange("POST", "/reconciliations", PSMS, review, 200);
        assertThat(exception.path("result").asText()).isEqualTo("EXCEPTION_RECORDED");
        assertThat(exception.path("physical_outcome").asText()).isEqualTo("OCCUPANCY_RETAINED");
        assertThat(exchange("POST", "/reconciliations", PSMS, review, 200)).isEqualTo(exception);
        ObjectNode resume = review.deepCopy().put("check_type", "RESUME_CHECK");
        exchange("POST", "/reconciliations", PSMS, resume, 409);
        resume.put("request_id", UUID.randomUUID().toString());
        assertThat(exchange("POST", "/reconciliations", PSMS, resume, 200).path("result").asText()).isEqualTo("BLOCKED");
        String noticeId = permit + ":revoke:2";
        deliver(noticeId, 1);
        assertThat(exchange("GET", permitPath, PSMS, null, 200).path("recipient_ack_status").path("revocation").asText())
                .isEqualTo("PENDING");
        clock.advance(2);
        deliver(noticeId, 2);
        JsonNode notice = callback.recorded.get(noticeId);
        assertThat(callback.deliveries(noticeId)).containsExactly(notice, notice);
        assertThat(notice.path("permit_id").asText()).isEqualTo(permit);
        assertThat(notice.path("action_instance_id").asText()).isEqualTo(action);
        assertThat(notice.path("trace_id").asText()).isEqualTo("psms-pilot-test");

        ObjectNode businessAck = ack(taskId, permit, 2, noticeId);
        exchange("POST", "/acknowledgements", PSMS, businessAck.deepCopy().put("permit_revision", 1), 409);
        JsonNode received = exchange("POST", "/acknowledgements", PSMS, businessAck, 200);
        assertThat(received.path("late").asBoolean()).isFalse();
        assertThat(exchange("POST", "/acknowledgements", PSMS, businessAck, 200)).isEqualTo(received);
        exchange("POST", "/acknowledgements", PSMS, businessAck.deepCopy().put("ack_type", "REJECTED"), 409);
        assertThat(exchange("GET", permitPath, PSMS, null, 200).path("recipient_ack_status").path("revocation").asText())
                .isEqualTo("RECEIVED");

        JsonNode replay = exchange("POST", "/permit-requests", PSMS, request, 200);
        assertThat(replay.path("decision").asText()).isEqualTo("PASS");
        assertThat(replay.path("permit_state").asText()).isEqualTo("REVOKED");
        assertThat(replay.path("current_permit_revision").asInt()).isEqualTo(2);
        report(clock.instant(), true, clock.instant(), true);
        assertThat(exchange("POST", "/permit-requests", PSMS, request(taskId, 1, action), 200)
                .path("blocking_reasons")).isEqualTo(JSON.createArrayNode().add("RECOVERY_REQUIRED"));
        String otherTaskId = "WO-STEEL-SIM-" + UUID.randomUUID();
        JsonNode otherTask = exchange("PUT", "/tasks/" + otherTaskId, PSMS, task(otherTaskId, 1), 200);
        JsonNode otherApplication = exchange("POST", "/permit-requests", PSMS,
                request(otherTaskId, 1, otherTask.path("action_instance_id").asText()), 200);
        assertThat(otherApplication.path("decision").asText()).isEqualTo("HOLD");
        assertThat(otherApplication.path("blocking_reasons")).isEqualTo(JSON.createArrayNode().add("RESOURCE_CONFLICT"));
        resume.put("request_id", UUID.randomUUID().toString());
        assertThat(exchange("POST", "/reconciliations", PSMS, resume, 200).path("result").asText())
                .isEqualTo("PENDING_VERIFICATION");
        exchange("POST", "/facts/batch", FACILITY, facts(fact(STOPPED_SIGNAL, DEVICE, clock.instant(), true)), 200);
        resume.put("request_id", UUID.randomUUID().toString());
        assertThat(exchange("POST", "/reconciliations", PSMS, resume, 200).path("result").asText()).isEqualTo("READY_FOR_REAPPLY");
        JsonNode newPermit = exchange("POST", "/permit-requests", PSMS, request(taskId, 1, action), 200);
        assertThat(newPermit.path("decision").asText()).isEqualTo("PASS");
        String newId = newPermit.path("permit_id").asText();
        assertThat(newId).isNotEmpty().isNotEqualTo(permit);
        exchange("POST", "/acknowledgements", PSMS, ack(taskId, newId, 1, newPermit.path("issue_message_id").asText()), 200);
        assertThat(exchange("GET", permitPath, PSMS, null, 200).path("permit_state").asText()).isEqualTo("REVOKED");
        JsonNode timeline = exchange("GET", taskPath + "/timeline" + SCOPE_QUERY + "&include_psms=true", PSMS, null, 200);
        assertThat(timeline.path("events").toString()).contains("TASK_REGISTERED", "SIGNAL_STALE", "ZONE_OCCUPIED",
                "PSMS_BUSINESS_ACK", "RECOVERY_REVIEWED", "READY_FOR_REAPPLY", newId);
        assertThat(timeline.path("psms_timeline_status").asText()).isEqualTo("MATCHED");
        assertThat(timeline.path("psms_timeline").path("task_id").asText()).isEqualTo(taskId);
        assertThat(store.transaction(() -> store.db.queryForObject("SELECT count(*) FROM current_fact", Integer.class))).isZero();
        expireUnusedPermit(newId);
    }

    @Test
    void blockedAssessmentReconcilesWithoutIssuingPermit() throws Exception {
        String taskId = "WO-STEEL-BLOCKED-" + UUID.randomUUID();
        String taskPath = "/tasks/" + taskId;
        JsonNode registered = exchange("PUT", taskPath, PSMS, task(taskId, 1), 200);
        String action = registered.path("action_instance_id").asText();
        report(clock.instant(), false, clock.instant(), true);

        JsonNode decision = exchange("POST", "/permit-requests", PSMS, request(taskId, 1, action), 200);
        assertThat(decision.path("decision").asText()).isEqualTo("HOLD");
        assertThat(decision.path("permit_id").isNull()).isTrue();
        String assessmentId = decision.path("assessment_id").asText();
        assertThat(assessmentId).isNotBlank();

        ObjectNode review = scope().put("request_id", UUID.randomUUID().toString()).put("task_id", taskId)
                .put("task_revision", 1).put("action_instance_id", action).put("assessment_id", assessmentId)
                .put("check_type", "EXCEPTION_CHECK");
        exchange("POST", "/reconciliations", PSMS, review.deepCopy().put("task_revision", 2), 409);
        exchange("POST", "/reconciliations", PSMS,
                review.deepCopy().put("assessment_id", UUID.randomUUID().toString()), 409);
        JsonNode exception = exchange("POST", "/reconciliations", PSMS, review, 200);
        assertThat(exception.path("result").asText()).isEqualTo("EXCEPTION_RECORDED");
        assertThat(exception.path("task_id").asText()).isEqualTo(taskId);
        assertThat(exception.path("task_revision").asInt()).isEqualTo(1);
        assertThat(exception.path("action_instance_id").asText()).isEqualTo(action);
        assertThat(exception.path("assessment_id").asText()).isEqualTo(assessmentId);
        assertThat(exception.path("permit_id").isNull()).isTrue();
        assertThat(exception.path("blocking_reasons")).isEqualTo(JSON.createArrayNode().add("DOOR_NOT_OPEN"));
        assertThat(exception.path("evidence_refs")).isNotEmpty();
        assertThat(exchange("POST", "/reconciliations", PSMS, review, 200)).isEqualTo(exception);

        ObjectNode resume = review.deepCopy().put("request_id", UUID.randomUUID().toString())
                .put("check_type", "RESUME_CHECK");
        assertThat(exchange("POST", "/reconciliations", PSMS, resume, 200).path("result").asText()).isEqualTo("BLOCKED");
        clock.advance(1);
        report(clock.instant(), true, clock.instant(), true);
        JsonNode ready = exchange("POST", "/reconciliations", PSMS,
                resume.put("request_id", UUID.randomUUID().toString()), 200);
        assertThat(ready.path("result").asText()).isEqualTo("READY_FOR_REAPPLY");
        assertThat(ready.path("physical_outcome").asText()).isEqualTo("NOT_STARTED");
        assertThat(ready.path("permit_id").isNull()).isTrue();
        assertThat(store.transaction(() -> store.db.queryForObject(
                "SELECT count(*) FROM permit WHERE action_instance_id = ?", Long.class, action))).isZero();
        assertThat(exchange("GET", taskPath + "/timeline" + SCOPE_QUERY, PSMS, null, 200).path("events").toString())
                .contains("RECOVERY_REVIEWED", assessmentId);
    }

    @Test
    void ehmsReadsAllTenFeedbackPointsAndRejectsOfflineReplaysAsCurrentFacts() throws Exception {
        String path = "/interlock-feedback" + SCOPE_QUERY + "&asset_id=" + CRANE;
        exchange("GET", path, PSMS, null, 403);
        exchange("GET", path.replace(ZONE, "EAST_GATE"), EHMS, null, 403);
        List<String> hard = List.of("estop_active", "protection_ok", "movement_inhibited", "travel_limit_ok",
                "hoist_limit_ok", "anti_collision_ok");
        List<String> general = List.of("mode", "ready", "brake_engaged", "stopped");
        List<String> fields = java.util.stream.Stream.concat(hard.stream(), general.stream()).toList();

        JsonNode missing = exchange("GET", path, EHMS, null, 200);
        assertThat(missing.path("signals").size()).isEqualTo(10);
        assertThat(missing.path("overall_feedback_status").asText()).isEqualTo("UNAVAILABLE");
        for (String field : fields) {
            assertFeedback(missing, field, "UNCERTAIN", "SIGNAL_MISSING", JSON.nullNode());
        }
        ObjectNode replay = fact("crane.state.estop_active", CRANE, clock.instant(), false).put("cached", true);
        JsonNode offline = exchange("POST", "/facts/batch", FACILITY, facts(replay), 200).path("results").get(0);
        assertThat(offline.path("status").asText()).isEqualTo("QUARANTINED");
        assertThat(offline.path("reason_code").asText()).isEqualTo("CACHED_REPLAY");
        assertFeedback(exchange("GET", path, EHMS, null, 200), "estop_active", "UNCERTAIN", "SIGNAL_MISSING", JSON.nullNode());

        ObjectNode[] measured = fields.stream().map(field -> {
            ObjectNode sample = fact("crane.state." + field, CRANE, clock.instant(), !field.equals("estop_active"));
            return field.equals("mode") ? sample.put("value", "AUTO") : sample;
        }).toArray(ObjectNode[]::new);
        exchange("POST", "/facts/batch", FACILITY, facts(measured), 200);
        clock.advance(3);
        JsonNode fresh = exchange("GET", path, EHMS, null, 200);
        assertThat(fresh.path("overall_feedback_status").asText()).isEqualTo("AVAILABLE");
        assertThat(fresh.has("permit_id")).isFalse();
        assertThat(fresh.has("decision")).isFalse();
        assertThat(fresh.has("clearance_status")).isFalse();
        for (int index = 0; index < fields.size(); index++) {
            String field = fields.get(index);
            assertFeedback(fresh, field, "GOOD", null, measured[index].path("value"));
            assertThat(feedback(fresh, field).path("fact_type").asText()).isEqualTo("MEASURED");
            assertThat(feedback(fresh, field).path("evidence_ref")).isEqualTo(measured[index].path("event_id"));
        }

        clock.advance(2);
        JsonNode stale = exchange("GET", path, EHMS, null, 200);
        for (String field : hard) {
            assertFeedback(stale, field, "STALE", "HARD_SIGNAL_EXPIRED_GT_3000MS", JSON.nullNode());
        }
        for (int index = hard.size(); index < fields.size(); index++) {
            assertFeedback(stale, fields.get(index), "STALE", "SOURCE_STALE_GT_3000MS", measured[index].path("value"));
        }
        clock.advance(1);
        JsonNode expired = exchange("GET", path, EHMS, null, 200);
        for (String field : general) {
            assertFeedback(expired, field, "STALE", "SOURCE_EXPIRED_GT_5000MS", JSON.nullNode());
        }
        ObjectNode conflict = fact("crane.state.travel_limit_ok", CRANE, clock.instant(), false).put("quality_code", "BAD");
        ObjectNode command = fact("crane.state.stopped", CRANE, clock.instant(), true).put("fact_type", "COMMAND_ONLY");
        exchange("POST", "/facts/batch", FACILITY, facts(conflict, command), 200);
        JsonNode changed = exchange("GET", path + "&signal_keys=travel_limit_ok,stopped", EHMS, null, 200);
        assertThat(changed.path("signals").size()).isEqualTo(2);
        assertFeedback(changed, "travel_limit_ok", "BAD", "SIGNAL_CONFLICT", JSON.nullNode());
        assertFeedback(changed, "stopped", "UNCERTAIN", "COMMAND_WITHOUT_PHYSICAL_FEEDBACK", JSON.nullNode());
        assertThat(feedback(changed, "stopped").path("fact_type").asText()).isEqualTo("COMMAND_ONLY");
    }

    @Test
    void dtsReadsCadAndReplaysUnconfirmedAlertsFromTheSameAlertCenter() throws Exception {
        String scope = SCOPE_QUERY + "&coordinate_version=CAD-ZSB-V1.1";
        JsonNode overlay = exchange("GET", "/dts/overlay" + scope, DTS, null, 200);
        assertThat(overlay.path("fences").size()).isEqualTo(4);
        assertThat(overlay.path("cameras").size()).isEqualTo(6);
        assertThat(overlay.path("anti_collision_pairs").size()).isEqualTo(3);
        exchange("GET", "/dts/overlay" + scope.replace(REGION, "XIZANG_TIE"), DTS, null, 403);
        exchange("GET", "/dts/alerts" + scope, EHMS, null, 403);

        SocketReader original = new SocketReader();
        WebSocket first = dtsSocket(scope, original);
        String taskId = "WO-STEEL-SIM-" + UUID.randomUUID();
        JsonNode registered = exchange("PUT", "/tasks/" + taskId, PSMS, task(taskId, 1), 200);
        String action = registered.path("action_instance_id").asText();
        report(clock.instant(), true, clock.instant(), true);
        JsonNode issued = exchange("POST", "/permit-requests", PSMS, request(taskId, 1, action), 200);
        assertThat(issued.path("decision").asText()).isEqualTo("PASS");
        String permit = issued.path("permit_id").asText();
        report(clock.instant(), true, clock.instant(), false);

        JsonNode event = original.eventForTask(taskId);
        String id = event.path("event_id").asText();
        assertThat(event.path("event_type").asText()).isEqualTo("FENCE_TRIGGERED");
        assertThat(event.path("permit_id").asText()).isEqualTo(permit);
        assertThat(event.path("trace_id").asText()).isEqualTo("psms-pilot-test");
        assertThat(event.path("detail_deep_link").asText()).contains("/safety/alerts?eventId=" + id + "&source=dts");
        assertThat(event.path("detail_deep_link").asText()).contains("taskId=" + taskId, "traceId=psms-pilot-test");
        assertThat(event.path("camera_refs").toString()).contains("CAM-04", "CAM-05");
        JsonNode detail = response(HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/alerts/" + id))
                .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString()), 200);
        assertThat(detail.path("id").asText()).isEqualTo(id);
        assertThat(exchange("GET", "/dts/alerts" + scope, DTS, null, 200).path("alerts").toString()).contains(id);
        first.sendClose(WebSocket.NORMAL_CLOSURE, "reconnect").join();

        SocketReader reconnect = new SocketReader();
        WebSocket second = dtsSocket(scope, reconnect);
        assertThat(reconnect.eventForTask(taskId)).isEqualTo(event);
        second.sendText(JSON.createObjectNode().put("type", "ACK").put("event_id", id)
                .put("event_version", event.path("event_version").asText()).toString(), true).join();
        second.sendClose(WebSocket.NORMAL_CLOSURE, "confirmed").join();
        reconnect.closed.get(5, TimeUnit.SECONDS);

        SocketReader confirmed = new SocketReader();
        WebSocket third = dtsSocket(scope, confirmed);
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(4)).untilAsserted(() ->
                assertThat(confirmed.events).noneMatch(item -> id.equals(item.path("event_id").asText())));
        third.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        reportSafeAfterWithdrawal();
        assertThat(exchange("POST", "/reconciliations", PSMS, review(taskId, 1, action, permit), 200)
                .path("result").asText()).isEqualTo("READY_FOR_REAPPLY");
    }

    private static JsonNode feedback(JsonNode body, String field) {
        for (JsonNode signal : body.path("signals")) {
            if (("crane.state." + field).equals(signal.path("signal_key").asText())) return signal;
        }
        throw new AssertionError("Missing feedback for " + field);
    }

    private static void assertFeedback(JsonNode body, String field, String quality, String reason, JsonNode value) {
        JsonNode point = feedback(body, field);
        assertThat(point.path("quality_code").asText()).as(field).isEqualTo(quality);
        assertThat(point.path("reason").asText(null)).as(field).isEqualTo(reason);
        assertThat(point.path("value")).as(field).isEqualTo(value);
    }

    private WebSocket dtsSocket(String scope, SocketReader reader) {
        return HTTP.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + jwt(DTS, "scs"))
                .buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws/v1/safety/dts-events" + scope), reader).join();
    }

    private static final class SocketReader implements WebSocket.Listener {
        private final BlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();
        private final CompletableFuture<Void> closed = new CompletableFuture<>();
        private final StringBuilder text = new StringBuilder();

        @Override
        public java.util.concurrent.CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                try {
                    events.add(JSON.readTree(text.toString()));
                    text.setLength(0);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            socket.request(1);
            return null;
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
            closed.complete(null);
            return null;
        }

        JsonNode eventForTask(String taskId) {
            return await().atMost(Duration.ofSeconds(8)).until(() -> events.stream()
                    .filter(event -> taskId.equals(event.path("task_id").asText())).findFirst().orElse(null), Objects::nonNull);
        }
    }

    @Test
    void taskRevisionWithdrawsOldPermitAndUnconfirmedDeliveryEscalatesFromFirstAttempt() throws Exception {
        String taskId = "WO-STEEL-SIM-" + UUID.randomUUID();
        String taskPath = "/tasks/" + taskId;
        ObjectNode initial = task(taskId, 1);
        JsonNode registered = exchange("PUT", taskPath, PSMS, initial, 200);
        report(clock.instant(), true, clock.instant(), true);
        ObjectNode request = request(taskId, 1, registered.path("action_instance_id").asText());
        JsonNode issued = exchange("POST", "/permit-requests", PSMS, request, 200);
        String permit = issued.path("permit_id").asText();
        assertThat(issued.path("decision").asText()).isEqualTo("PASS");

        exchange("PUT", taskPath, PSMS, initial.deepCopy().put("task_revision", 2), 409);
        JsonNode revised = exchange("PUT", taskPath, PSMS, task(taskId, 2), 200);
        assertThat(revised.path("action_instance_id").asText()).isNotEqualTo(registered.path("action_instance_id").asText());
        exchange("PUT", taskPath, PSMS, initial, 409);
        exchange("POST", "/permit-requests", PSMS, request.deepCopy().put("request_id", UUID.randomUUID().toString()), 409);

        String message = permit + ":revoke:2";
        deliver(message, 1);
        // Represent a message that waited in the queue, with its actual first-send timestamp unchanged.
        store.transaction(() -> store.db.update("UPDATE event_outbox SET created_at = ? WHERE message_id = ?",
                PsmsPilotStore.timestamp(clock.instant().minusSeconds(10)), message));
        assertThat(outboxState(message)).isEqualTo("DELIVERED");
        for (int attempt = 2; attempt <= 4; attempt++) {
            clock.advance(2);
            deliver(message, attempt);
        }
        assertThat(outboxState(message)).isEqualTo("RECONCILE_REQUIRED");
        clock.advance(2);
        await().during(Duration.ofMillis(2_200)).atMost(Duration.ofSeconds(7)).untilAsserted(() ->
                assertThat(callback.deliveries(message)).hasSize(4).containsOnly(callback.recorded.get(message)));
        assertThat(exchange("POST", "/acknowledgements", PSMS, ack(taskId, permit, 2, message), 200)
                .path("late").asBoolean()).isTrue();
        JsonNode timeline = exchange("GET", taskPath + "/timeline" + SCOPE_QUERY, PSMS, null, 200);
        assertThat(timeline.path("events").toString()).contains("TASK_REVISION_CHANGED", "REVOCATION_ACK_TIMEOUT");
        assertThat(store.transaction(() -> store.db.queryForObject("SELECT count(*) FROM safety_alert WHERE dedup_key = ?",
                Integer.class, message))).isEqualTo(1);

        reportSafeAfterWithdrawal();
        String newAction = revised.path("action_instance_id").asText();
        JsonNode blocked = exchange("POST", "/permit-requests", PSMS, request(taskId, 2, newAction), 200);
        assertThat(blocked.path("decision").asText()).isEqualTo("HOLD");
        assertThat(blocked.path("blocking_reasons")).isEqualTo(JSON.createArrayNode().add("RESOURCE_CONFLICT"));
        JsonNode recovered = exchange("POST", "/reconciliations", PSMS,
                review(taskId, 1, registered.path("action_instance_id").asText(), permit), 200);
        assertThat(recovered.path("result").asText()).isEqualTo("READY_FOR_REAPPLY");
        assertThat(recovered.path("task_revision").asInt()).isEqualTo(1);
        JsonNode issuedAfterReview = exchange("POST", "/permit-requests", PSMS, request(taskId, 2, newAction), 200);
        assertThat(issuedAfterReview.path("decision").asText()).isEqualTo("PASS");
        expireUnusedPermit(issuedAfterReview.path("permit_id").asText());
    }

    private ObjectNode review(String taskId, int revision, String action, String permit) {
        return scope().put("request_id", UUID.randomUUID().toString()).put("task_id", taskId).put("task_revision", revision)
                .put("action_instance_id", action).put("permit_id", permit).put("permit_revision", 2)
                .put("check_type", "RESUME_CHECK");
    }

    private void reportSafeAfterWithdrawal() throws Exception {
        clock.advance(1);
        var now = clock.instant();
        exchange("POST", "/facts/batch", FACILITY, facts(fact(DOOR_SIGNAL, DOOR, now, true),
                fact(CLEAR_SIGNAL, FENCE, now, true), fact(STOPPED_SIGNAL, DEVICE, now, true)), 200);
    }

    private void expireUnusedPermit(String permitId) throws Exception {
        clock.advance(121);
        assertThat(exchange("GET", "/permits/" + permitId + SCOPE_QUERY, PSMS, null, 200)
                .path("permit_state").asText()).isEqualTo("EXPIRED");
    }

    private void deliver(String message, int count) {
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> assertThat(callback.deliveries(message)).hasSize(count));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(outboxState(message)).isNotEqualTo("SENDING"));
    }

    private String outboxState(String message) {
        return store.transaction(() -> store.db.queryForObject("SELECT state_code FROM event_outbox WHERE message_id = ?", String.class, message));
    }

    private ObjectNode task(String taskId, int revision) {
        ObjectNode body = scope().put("task_id", taskId).put("task_revision", revision).put("material_category", "REBAR")
                .put("process_version", PROCESS).put("step_id", STEP).put("bay_id", "BAY-07")
                .put("span_code", "SIM-SPAN-01").put("location_code", "SIM-LOC-01-01");
        body.putArray("device_ids").add(DEVICE);
        body.putObject("zone_state_signal").put("signal_id", "zone-" + UUID.randomUUID()).put("zone_id", ZONE)
                .put("operation", "ENABLE").put("requested_at", PsmsPermitService.time(clock.instant()));
        return body;
    }

    private ObjectNode request(String taskId, int revision, String action) {
        ObjectNode body = scope().put("request_id", "request-" + UUID.randomUUID()).put("source_id", PSMS)
                .put("task_id", taskId).put("task_revision", revision).put("process_version", PROCESS).put("step_id", STEP)
                .put("action_instance_id", action).put("requested_action", ACTION).put("source_zone_id", ZONE)
                .put("requested_time", PsmsPermitService.time(clock.instant()));
        body.putArray("device_ids").add(DEVICE);
        body.putArray("route_or_door_ids").add(DOOR);
        body.putArray("predecessor_receipt_ids");
        return body;
    }

    private ObjectNode ack(String task, String permit, int revision, String message) {
        return scope().put("task_id", task).put("permit_id", permit).put("permit_revision", revision).put("message_id", message)
                .put("ack_type", "RECEIVED").put("received_at", PsmsPermitService.time(clock.instant()));
    }

    private void report(Instant doorTime, boolean door, Instant zoneTime, boolean clear) throws Exception {
        JsonNode result = exchange("POST", "/facts/batch", FACILITY,
                facts(fact(DOOR_SIGNAL, DOOR, doorTime, door), fact(CLEAR_SIGNAL, FENCE, zoneTime, clear)), 200);
        for (JsonNode entry : result.path("results")) assertThat(entry.path("status").asText()).isEqualTo("ACCEPTED");
    }

    private static ObjectNode fact(String signal, String object, Instant at, boolean value) {
        return JSON.createObjectNode().put("event_id", "fact-" + UUID.randomUUID()).put("site_id", SITE).put("source_id", FACILITY)
                .put("signal_key", signal).put("stream_id", signal).put("source_session_id", SESSION).put("seq", SEQ.incrementAndGet())
                .put("object_id", object).put("ts_event", PsmsPermitService.time(at)).put("quality_code", "GOOD")
                .put("simulated", true).put("cached", false).put("value", value);
    }

    private static ObjectNode facts(ObjectNode... events) {
        ObjectNode body = scope();
        body.putArray("events").addAll(List.of(events));
        return body;
    }

    private static ObjectNode scope() {
        return JSON.createObjectNode().put("project_id", PROJECT).put("region_id", REGION).put("site_id", SITE).put("zone_id", ZONE);
    }

    private JsonNode exchange(String method, String path, String subject, JsonNode body, int expected) throws Exception {
        return response(HTTP.send(httpRequest(method, path, subject, body), HttpResponse.BodyHandlers.ofString()), expected);
    }

    private HttpRequest httpRequest(String method, String path, String subject, JsonNode body) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + API + path))
                .timeout(Duration.ofSeconds(10)).header("X-Trace-Id", "psms-pilot-test");
        if (subject != null) request.header("Authorization", "Bearer " + jwt(subject, "scs"));
        return body == null ? request.method(method, HttpRequest.BodyPublishers.noBody()).build()
                : request.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body.toString())).build();
    }

    private static JsonNode response(HttpResponse<String> response, int expected) throws IOException {
        assertThat(response.statusCode()).as("%s %s", response.request().uri(), response.body()).isEqualTo(expected);
        return JSON.readTree(response.body());
    }

    private static String jwt(String subject, String audience) {
        try {
            var encoder = Base64.getUrlEncoder().withoutPadding();
            String headers = encoder.encodeToString(JSON.writeValueAsBytes(Map.of("alg", "HS256", "typ", "JWT")));
            long now = Instant.now().getEpochSecond();
            String claims = encoder.encodeToString(JSON.writeValueAsBytes(Map.of("iss", ISSUER, "sub", subject,
                    "aud", audience, "nbf", now - 1, "exp", now + 3_600,
                    "permissions", EHMS.equals(subject) ? List.of(PilotCraneFeedback.PERMISSION) : List.of())));
            String input = headers + "." + claims;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return input + "." + encoder.encodeToString(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClockConfiguration {
        @Bean @Primary PilotClock pilotTestClock() { return new PilotClock(); }
    }

    static class PilotClock extends Clock {
        private final AtomicReference<Instant> current = new AtomicReference<>(Instant.now().truncatedTo(ChronoUnit.MILLIS));
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        @Override public Instant instant() { return current.get(); }
        void moveTo(Instant time) { current.set(time); }
        void advance(long seconds) { current.updateAndGet(time -> time.plusSeconds(seconds)); }
    }

    static class S1Callback {
        private final HttpServer server;
        private final AtomicReference<Clock> wmsClock = new AtomicReference<>(Clock.systemUTC());
        private final Map<String, List<JsonNode>> attempts = new ConcurrentHashMap<>();
        private final Map<String, JsonNode> recorded = new ConcurrentHashMap<>();

        S1Callback() {
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                var verifier = new JwtVerifier(SECRET, ISSUER, 0, JSON);
                server.createContext("/api/integrations/scs/permit-revocations", exchange -> {
                    try (exchange) {
                        String auth = exchange.getRequestHeaders().getFirst("Authorization");
                        if (auth == null || !auth.startsWith("Bearer ") || !exchange.getRequestMethod().equals("POST")) {
                            exchange.sendResponseHeaders(401, -1);
                            return;
                        }
                        JsonNode claims = verifier.verify(auth.substring(7));
                        if (!claims.path("sub").asText().equals(SCS) || !claims.path("aud").asText().equals("psms")) {
                            exchange.sendResponseHeaders(403, -1);
                            return;
                        }
                        JsonNode body = JSON.readTree(exchange.getRequestBody());
                        String message = body.path("message_id").asText();
                        JsonNode original = recorded.putIfAbsent(message, body);
                        if (original != null && !original.equals(body)) {
                            exchange.sendResponseHeaders(409, -1);
                            return;
                        }
                        attempts.computeIfAbsent(message, ignored -> new CopyOnWriteArrayList<>()).add(body);
                        exchange.sendResponseHeaders(200, -1);
                    }
                });
                server.createContext("/api/integrations/scs/tasks/", exchange -> {
                    try (exchange) {
                        var uri = exchange.getRequestURI();
                        if (!exchange.getRequestMethod().equals("GET") || !("site_id=" + SITE).equals(uri.getQuery())) {
                            exchange.sendResponseHeaders(400, -1);
                            return;
                        }
                        String auth = exchange.getRequestHeaders().getFirst("Authorization");
                        if (auth == null || !auth.startsWith("Bearer ")) {
                            exchange.sendResponseHeaders(401, -1);
                            return;
                        }
                        JsonNode claims = verifier.verify(auth.substring(7));
                        if (!SCS.equals(claims.path("sub").asText()) || !"psms".equals(claims.path("aud").asText())) {
                            exchange.sendResponseHeaders(403, -1);
                            return;
                        }
                        String taskId = uri.getPath().split("/")[5];
                        ObjectNode timeline = scope().put("task_id", taskId).put("task_revision", 1);
                        timeline.putArray("events").addObject().put("event_type", "PSMS_RECOVERY_CHECKED");
                        byte[] bytes = JSON.writeValueAsBytes(timeline);
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                });
                server.createContext("/api/v1/wms/steel-location-status", exchange -> {
                    try (exchange) {
                        if (!exchange.getRequestMethod().equals("GET") || exchange.getRequestHeaders().getFirst("X-Trace-Id") == null) {
                            exchange.sendResponseHeaders(400, -1);
                            return;
                        }
                        String auth = exchange.getRequestHeaders().getFirst("Authorization");
                        if (auth == null || !auth.startsWith("Bearer ")) {
                            exchange.sendResponseHeaders(401, -1);
                            return;
                        }
                        JsonNode claims = verifier.verify(auth.substring(7));
                        if (!SCS.equals(claims.path("sub").asText()) || !"wms".equals(claims.path("aud").asText())) {
                            exchange.sendResponseHeaders(403, -1);
                            return;
                        }
                        Instant now = wmsClock.get().instant();
                        ObjectNode body = JSON.createObjectNode().put("bay_id", "BAY-07").put("stock_revision", 1)
                                .put("remaining_bearing_kg", 8000).put("batch_id", "steel-pilot-test")
                                .put("ts_event", PsmsPermitService.time(now)).put("quality_code", "GOOD")
                                .put("inventory_in_progress", false).put("isolation_active", false).put("stock_frozen", false);
                        for (String pair : exchange.getRequestURI().getRawQuery().split("&")) {
                            String[] value = pair.split("=", 2);
                            body.put(value[0], URLDecoder.decode(value[1], StandardCharsets.UTF_8));
                        }
                        body.putObject("lock").put("lock_id", "steel-pilot-lock").put("status", "LOCKED")
                                .put("direction", "INBOUND").put("lock_revision", 1)
                                .put("valid_until", PsmsPermitService.time(now.plusSeconds(60)));
                        byte[] bytes = JSON.writeValueAsBytes(body);
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                });
                server.start();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        String baseUrl() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        List<JsonNode> deliveries(String message) { return attempts.getOrDefault(message, List.of()); }
    }
}
