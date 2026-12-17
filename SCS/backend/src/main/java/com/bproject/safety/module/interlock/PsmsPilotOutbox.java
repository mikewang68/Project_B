package com.bproject.safety.module.interlock;

import static com.bproject.safety.module.interlock.PsmsPilotProtocol.*;
import static com.bproject.safety.module.interlock.PsmsPilotStore.*;

import com.bproject.safety.common.error.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.util.UriUtils;

final class PsmsPilotOutbox {
    private static final Logger log = LoggerFactory.getLogger(PsmsPilotOutbox.class);
    private static final Duration INTERVAL = Duration.ofSeconds(2);
    private static final Duration ACK_DEADLINE = Duration.ofSeconds(6);
    private static final int MAX_ATTEMPTS = 4; // First send + three retries in the frozen PSMS contract.

    private final PsmsPilotStore store;
    private final Clock clock;
    private final URI callback;
    private final String callbackToken;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(INTERVAL).build();

    PsmsPilotOutbox(PsmsPilotStore store, Clock clock, URI callback, String callbackToken) {
        this.store = store;
        this.clock = clock;
        this.callback = callback;
        this.callbackToken = callbackToken;
    }

    void enqueue(String messageId, String permitId, int revision, String type, ObjectNode body, Instant now) {
        boolean callbackDue = "PERMIT_REVOKED".equals(type);
        store.db.update("""
                INSERT INTO event_outbox (message_id, site_id, aggregate_type, aggregate_id, aggregate_revision,
                    message_type, recipient_source_id, payload, payload_hash, next_attempt_at, created_at)
                VALUES (?, ?, 'PERMIT', ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?)
                """, messageId, SITE, permitId, revision, type, PSMS, body.toString(), hash(body.toString()),
                callbackDue ? timestamp(now) : null, timestamp(now));
    }

    ObjectNode acknowledge(AckInput ack, JsonNode raw, Instant now, String trace) {
        Message message = store.one("""
                SELECT message_id, payload, attempt_count, message_type, aggregate_id, aggregate_revision, state_code
                FROM event_outbox WHERE site_id = ? AND recipient_source_id = ? AND message_id = ?
                """, (rs, row) -> new Message(rs.getString("message_id"), store.node(rs.getString("payload")),
                rs.getInt("attempt_count"), rs.getString("message_type"), rs.getString("aggregate_id"),
                rs.getInt("aggregate_revision"), rs.getString("state_code")), SITE, PSMS, ack.messageId())
                .orElseThrow(() -> ApiException.notFound("找不到待确认的工艺消息"));
        if (!message.permitId().equals(ack.permitId()) || message.revision() != ack.permitRevision()
                || !message.body().path("task_id").asText().equals(ack.taskId())) {
            throw ApiException.conflict("回执的工单、许可或版次与原消息不符");
        }
        var existing = store.one("""
                SELECT payload, late FROM delivery_ack WHERE message_id = ? AND recipient_source_id = ? AND recipient_identity = ?
                """, (rs, row) -> new Receipt(store.node(rs.getString(1)), rs.getBoolean(2)), message.id(), PSMS, PSMS);
        if (existing.isPresent()) {
            if (!existing.get().body().equals(raw)) throw ApiException.conflict("同一消息的回执内容已变更");
            return receipt(ack, existing.get().late());
        }
        if (message.type().equals("PERMIT_REVOKED") && message.attempts() == 0) {
            throw ApiException.conflict("撤回消息尚未投递");
        }
        boolean late = message.state().equals("RECONCILE_REQUIRED");
        if (message.type().equals("PERMIT_REVOKED") && !late) {
            Instant first = firstAttempt(message.id()).orElseThrow();
            late = !now.isBefore(first.plus(ACK_DEADLINE));
            if (late) escalate(message, now);
        }
        store.db.update("""
                INSERT INTO delivery_ack (delivery_ack_id, message_id, recipient_source_id, recipient_identity,
                    aggregate_revision, ack_type, acked_at, late, request_hash, payload)
                VALUES (CAST(? AS uuid), ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                """, id(), message.id(), PSMS, PSMS, ack.permitRevision(), ack.ackType().name(),
                timestamp(now), late, hash(raw.toString()), raw.toString());
        boolean rejected = ack.ackType() == AckType.REJECTED;
        String state = late || rejected ? "RECONCILE_REQUIRED" : "ACKNOWLEDGED";
        store.db.update("UPDATE event_outbox SET state_code = ?, next_attempt_at = NULL WHERE message_id = ?", state, message.id());
        ObjectNode detail = receipt(ack, late);
        detail.put("task_revision", message.body().path("task_revision").asInt());
        store.audit("PSMS_BUSINESS_ACK", ack.taskId(), message.id(), PSMS, detail, now, trace);
        return receipt(ack, late);
    }

    String ackType(String messageId) {
        return store.one("SELECT ack_type FROM delivery_ack WHERE message_id = ? AND recipient_source_id = ? AND recipient_identity = ?",
                (rs, row) -> rs.getString(1), messageId, PSMS, PSMS).orElse("PENDING");
    }

    JsonNode psmsTimeline(String taskId, int revision, String trace) {
        String task = UriUtils.encodePathSegment(taskId, StandardCharsets.UTF_8);
        URI uri = callback.resolve("/api/integrations/scs/tasks/" + task + "/timeline?site_id=" + SITE);
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(INTERVAL).GET()
                .header("Authorization", "Bearer " + callbackToken).header("X-Trace-Id", trace == null ? id() : trace).build();
        try {
            HttpResponse<String> reply = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (reply.statusCode() == 200) {
                JsonNode body = store.node(reply.body());
                if (body != null && taskId.equals(body.path("task_id").textValue()) && SITE.equals(body.path("site_id").textValue())
                        && body.path("task_revision").isIntegralNumber() && body.path("task_revision").asInt() == revision
                        && body.path("events").isArray()) return body;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | IllegalStateException e) {
            log.debug("本机工艺时间线查询暂不可用", e);
        }
        return com.fasterxml.jackson.databind.node.NullNode.getInstance();
    }

    void dispatch() {
        List<Message> attempts = store.transaction(() -> claimDue(clock.instant()));
        for (Message message : attempts) {
            String delivery = send(message);
            store.transaction(() -> {
                store.db.update("""
                        UPDATE event_outbox SET delivery_state = ?, state_code = CASE WHEN state_code = 'SENDING'
                            THEN ? ELSE state_code END WHERE message_id = ? AND attempt_count = ?
                        """, delivery, delivery.equals("HTTP_OK") ? "DELIVERED" : "RETRYING", message.id(), message.attempts());
                return null;
            });
        }
    }

    private List<Message> claimDue(Instant now) {
        return store.db.query("""
                SELECT message_id, payload, attempt_count, message_type, aggregate_id, aggregate_revision, state_code
                FROM event_outbox WHERE site_id = ? AND recipient_source_id = ? AND message_type = 'PERMIT_REVOKED'
                    AND next_attempt_at <= ? AND state_code IN ('PENDING','SENDING','DELIVERED','RETRYING')
                ORDER BY next_attempt_at, created_at, message_id
                """, (rs, row) -> new Message(rs.getString("message_id"), store.node(rs.getString("payload")),
                rs.getInt("attempt_count"), rs.getString("message_type"), rs.getString("aggregate_id"),
                rs.getInt("aggregate_revision"), rs.getString("state_code")), SITE, PSMS, timestamp(now))
                .stream().map(message -> claim(message, now)).flatMap(java.util.Optional::stream).toList();
    }

    private java.util.Optional<Message> claim(Message message, Instant now) {
        Instant started = firstAttempt(message.id()).orElse(now);
        if (message.attempts() == 0) {
            store.audit("REVOCATION_FIRST_ATTEMPT", message.taskId(), message.id(), SCS,
                    message.body().deepCopy(), now, message.trace());
        }
        Instant deadline = started.plus(ACK_DEADLINE);
        boolean overdue = !now.isBefore(deadline);
        if (overdue) escalate(message, now);
        boolean send = message.attempts() < MAX_ATTEMPTS;
        int count = send ? message.attempts() + 1 : message.attempts();
        Instant next = now.plus(INTERVAL);
        if (count == MAX_ATTEMPTS || next.isAfter(deadline)) next = deadline;
        store.db.update("""
                UPDATE event_outbox SET state_code = ?, attempt_count = ?, next_attempt_at = ?, last_attempt_at = ?
                WHERE message_id = ?
                """, overdue ? "RECONCILE_REQUIRED" : "SENDING", count, overdue ? null : timestamp(next), timestamp(now), message.id());
        return send ? java.util.Optional.of(new Message(message.id(), message.body(), count, message.type(),
                message.permitId(), message.revision(), message.state())) : java.util.Optional.empty();
    }

    private java.util.Optional<Instant> firstAttempt(String messageId) {
        return store.one("""
                SELECT occurred_at FROM audit_event WHERE site_id = ? AND action_code = 'REVOCATION_FIRST_ATTEMPT' AND request_id = ?
                """, (rs, row) -> instant(rs, "occurred_at"), SITE, messageId);
    }

    private void escalate(Message message, Instant now) {
        ObjectNode detail = message.body().deepCopy();
        detail.put("reason_code", "PSMS_REVOCATION_ACK_TIMEOUT");
        store.db.update("""
                INSERT INTO safety_alert (alert_id, site_id, alert_no, permit_id, alert_type, severity, state_code,
                    dedup_key, title, detail, occurred_at)
                VALUES (CAST(? AS uuid), ?, ?, ?, 'PSMS_REVOCATION_ACK_TIMEOUT', 'WARNING', 'ESCALATED', ?, ?, CAST(? AS jsonb), ?)
                """, id(), SITE, "SIM-ACK-" + message.id(), message.permitId(), message.id(),
                "工艺系统未在时限内确认撤回", detail.toString(), timestamp(now));
        store.audit("REVOCATION_ACK_TIMEOUT", message.taskId(), message.id(), SCS, detail, now, message.trace());
    }

    private String send(Message message) {
        HttpRequest request = HttpRequest.newBuilder(callback).timeout(INTERVAL)
                .header("Authorization", "Bearer " + callbackToken)
                .header("X-Trace-Id", message.trace()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(message.body().toString())).build();
        try {
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            return status >= 200 && status < 300 ? "HTTP_OK" : "HTTP_FAILED";
        } catch (IOException e) {
            log.warn("工艺仿真撤回投递未确认 messageId={} attempt={}", message.id(), message.attempts());
            return "UNKNOWN";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "UNKNOWN";
        }
    }

    private ObjectNode receipt(AckInput ack, boolean late) {
        ObjectNode result = (ObjectNode) store.json(ack);
        return result.put("message_id", ack.messageId()).put("received_at", PsmsPermitService.time(ack.receivedAt()))
                .put("late", late).put("simulated", true);
    }

    private record Receipt(JsonNode body, boolean late) {}
    private record Message(String id, JsonNode body, int attempts, String type, String permitId, int revision, String state) {
        String taskId() { return body.path("task_id").asText(); }
        String trace() { return body.path("trace_id").asText(id()); }
    }
}
