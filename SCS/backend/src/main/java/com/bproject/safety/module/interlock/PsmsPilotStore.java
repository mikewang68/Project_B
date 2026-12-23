package com.bproject.safety.module.interlock;

import static com.bproject.safety.module.interlock.PsmsPilotProtocol.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The pilot uses the migrated interlock tables in its own loopback database. */
final class PsmsPilotStore {
    private static final String BUNDLE = "psms-steel-rail-sim-v1";
    private static final String TASKS = """
            SELECT t.task_binding_id, t.task_id, t.task_revision, t.business_goal, a.action_instance_id, a.state_code
            FROM task_binding t JOIN step_instance s ON s.task_binding_id = t.task_binding_id
            JOIN action_instance a ON a.step_instance_id = s.step_instance_id
            WHERE t.site_id = ? AND t.task_id = ? AND t.source_system = 'PSMS_SIMULATION'
            """;
    private static final String PERMITS = """
            SELECT p.permit_id, p.permit_revision, p.site_epoch, p.state_code, p.issued_at, p.valid_until,
                   p.revoked_at, p.revocation_reasons, t.task_id, t.task_revision, a.action_instance_id
            FROM permit p JOIN action_instance a ON a.action_instance_id = p.action_instance_id
            JOIN step_instance s ON s.step_instance_id = a.step_instance_id
            JOIN task_binding t ON t.task_binding_id = s.task_binding_id
            WHERE p.site_id = ? AND t.source_system = 'PSMS_SIMULATION'
            """;

    final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final ObjectMapper mapper;

    PsmsPilotStore(DataSource dataSource, ObjectMapper mapper) {
        this.db = new JdbcTemplate(dataSource);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.mapper = mapper;
    }

    <T> T transaction(Supplier<T> work) {
        return transactions.execute(status -> {
            db.execute("SET LOCAL search_path = " + com.bproject.safety.config.ScsDatabaseSchemas.interlock() + ", pg_catalog, pg_temp");
            // Serialize the pilot's task, fact, permit and outbox transitions at the site row.
            db.queryForObject("SELECT current_writer_epoch FROM site WHERE site_id = ? FOR UPDATE", Long.class, SITE);
            return work.get();
        });
    }

    Optional<Task> currentTask(String taskId) {
        return one(TASKS + " ORDER BY t.task_revision DESC LIMIT 1", this::taskRow, SITE, taskId);
    }

    Optional<Task> taskRevision(String taskId, int revision) {
        return one(TASKS + " AND t.task_revision = ?", this::taskRow, SITE, taskId, revision);
    }

    private Task taskRow(ResultSet rs, int row) throws SQLException {
        return new Task(rs.getString(1), rs.getString(2), rs.getInt(3), node(rs.getString(4)), rs.getString(5), rs.getString(6));
    }

    Task register(String taskId, TaskInput input, JsonNode body, Task previous, Instant now) {
        String binding = id();
        String step = id();
        String action = "action-" + id();
        db.update("""
                INSERT INTO task_binding (task_binding_id, site_id, task_id, task_revision, process_template_id,
                    source_system, source_task_id, business_goal, participant_bindings, object_bindings, route_bindings,
                    executor_bindings, state_code, registered_at, supersedes_task_binding_id)
                SELECT CAST(? AS uuid), ?, ?, ?, process_template_id, 'PSMS_SIMULATION', ?, CAST(? AS jsonb),
                    '{}', CAST(? AS jsonb), '{}', '{}', 'ACTIVE', ?, CAST(? AS uuid)
                FROM process_template WHERE site_id = ? AND bundle_id = ?
                """, binding, SITE, taskId, input.taskRevision(), taskId, body.toString(),
                json(input.deviceIds()).toString(), timestamp(now), previous == null ? null : previous.bindingId(), SITE, BUNDLE);
        db.update("""
                INSERT INTO step_instance (step_instance_id, task_binding_id, step_definition_id, state_code)
                SELECT CAST(? AS uuid), t.task_binding_id, s.step_definition_id, 'READY'
                FROM task_binding t JOIN step_definition s ON s.process_template_id = t.process_template_id
                WHERE t.task_binding_id = CAST(? AS uuid) AND s.step_code = ?
                """, step, binding, STEP);
        db.update("""
                INSERT INTO action_instance (action_instance_id, step_instance_id, action_definition_id, site_id,
                    task_id, task_revision, executor_source_id, source_zone_id, object_refs, route_refs, personnel_roles)
                SELECT ?, s.step_instance_id, d.action_definition_id, ?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), '{}'
                FROM step_instance s JOIN action_definition d ON d.step_definition_id = s.step_definition_id
                WHERE s.step_instance_id = CAST(? AS uuid) AND d.action_code = ?
                """, action, SITE, taskId, input.taskRevision(), EXECUTOR, ZONE, json(input.deviceIds()).toString(),
                json(List.of(DOOR)).toString(), step, ACTION);
        return currentTask(taskId).orElseThrow();
    }

    void supersede(Task task) {
        db.update("UPDATE task_binding SET state_code = 'SUPERSEDED' WHERE task_binding_id = CAST(? AS uuid)", task.bindingId());
    }

    boolean usedZoneSignal(String signalId) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM audit_event WHERE site_id = ? AND actor_id = ?
                AND action_code = 'TASK_REGISTERED' AND request_id = ?)
                """, Boolean.class, SITE, PSMS, signalId));
    }

    Optional<StoredRequest> request(String requestId) {
        return one("""
                SELECT r.request_payload, a.fact_snapshot FROM permit_request r JOIN assessment a
                ON a.permit_request_id = r.permit_request_id WHERE r.site_id = ? AND r.source_id = ? AND r.request_id = ?
                """, (rs, row) -> new StoredRequest(node(rs.getString(1)), (ObjectNode) node(rs.getString(2))),
                SITE, PSMS, requestId);
    }

    void recordAssessment(String requestKey, String assessment, PermitInput request, JsonNode raw, ObjectNode result,
                          List<ObjectNode> conditions, Instant now) {
        db.update("""
                INSERT INTO permit_request (permit_request_id, site_id, source_id, request_id, action_instance_id,
                    requested_action, requested_at, predecessor_receipt_ids, request_payload, request_hash, received_at)
                VALUES (CAST(? AS uuid), ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), ?, ?)
                """, requestKey, SITE, PSMS, request.requestId(), request.actionInstanceId(), request.requestedAction(),
                timestamp(request.requestedTime()), raw.path("predecessor_receipt_ids").isArray()
                        ? raw.path("predecessor_receipt_ids").toString() : "[]", raw.toString(), hash(raw.toString()), timestamp(now));
        db.update("""
                INSERT INTO assessment (assessment_id, permit_request_id, action_instance_id, assessment_seq,
                    assessment_kind, decision, rule_version, parameter_version, fact_snapshot, risk_results, input_quality,
                    blocking_reasons, assessed_at)
                VALUES (CAST(? AS uuid), CAST(? AS uuid), ?, 1, 'REQUEST', ?, ?, ?, CAST(? AS jsonb), '[]',
                    CAST(? AS jsonb), CAST(? AS jsonb), ?)
                """, assessment, requestKey, request.actionInstanceId(), result.path("decision").asText(), RULE,
                PARAMETERS, result.toString(), result.path("input_quality").toString(),
                result.path("blocking_reasons").toString(), timestamp(now));
        for (ObjectNode condition : conditions) {
            String sourceTime = condition.path("ts_event").asText(null);
            db.update("""
                    INSERT INTO condition_result (condition_result_id, assessment_id, condition_key, object_id, required,
                        expected_value, observed_value, source_id, ts_event, quality_code, result_code, reason_code, evidence_ref)
                    VALUES (CAST(? AS uuid), CAST(? AS uuid), ?, ?, true, CAST(? AS jsonb), CAST(? AS jsonb), ?, ?, ?, ?, ?, ?)
                    """, id(), assessment, condition.path("condition_key").asText(), condition.path("object_id").asText(),
                    condition.path("expected").toString(), condition.path("observed").toString(),
                    condition.path("source_id").asText(null), sourceTime == null ? null : timestamp(Instant.parse(sourceTime)),
                    condition.path("quality_code").asText(null), condition.path("result").asText(),
                    condition.path("reason_code").asText(null), condition.path("evidence_ref").asText(null));
        }
    }

    long epoch() {
        return db.queryForObject("SELECT current_writer_epoch FROM site WHERE site_id = ?", Long.class, SITE);
    }

    void issue(String permitId, Task task, String requestKey, String assessment, long epoch, Instant now, Instant until) {
        db.update("""
                INSERT INTO permit (permit_id, site_id, site_epoch, action_instance_id, permit_request_id, assessment_id,
                    executor_source_id, issued_at, valid_until, continuous_requirements)
                VALUES (?, ?, ?, ?, CAST(? AS uuid), CAST(? AS uuid), ?, ?, ?, CAST(? AS jsonb))
                """, permitId, SITE, epoch, task.actionId(), requestKey, assessment, EXECUTOR, timestamp(now),
                timestamp(until), json(CONTINUOUS).toString());
        db.update("""
                INSERT INTO permit_condition_snapshot (permit_id, condition_result_id)
                SELECT ?, condition_result_id FROM condition_result WHERE assessment_id = CAST(? AS uuid)
                """, permitId, assessment);
        db.update("UPDATE action_instance SET state_code = 'AUTHORIZED' WHERE action_instance_id = ?", task.actionId());
    }

    Optional<Permit> permit(String permitId) {
        return one(PERMITS + " AND p.permit_id = ?", this::permitRow, SITE, permitId);
    }

    Optional<Permit> lastRevoked(String actionId) {
        return one(PERMITS + " AND a.action_instance_id = ? AND p.state_code = 'REVOKED'"
                + " ORDER BY p.revoked_at DESC, p.issued_at DESC, p.permit_id DESC LIMIT 1", this::permitRow, SITE, actionId);
    }

    Optional<JsonNode> blockedAssessment(String assessmentId, String actionId) {
        return one("""
                SELECT fact_snapshot FROM assessment WHERE assessment_id = CAST(? AS uuid)
                    AND action_instance_id = ? AND decision IN ('HOLD','UNKNOWN')
                """, (rs, row) -> node(rs.getString(1)), assessmentId, actionId);
    }

    Optional<StoredRequest> reconciliation(String requestId) {
        return one("""
                SELECT detail -> 'request_payload', detail -> 'result_payload' FROM audit_event
                WHERE site_id = ? AND actor_id = ? AND entity_type = 'PSMS_SIMULATION_TASK'
                    AND action_code = 'RECOVERY_REVIEWED' AND request_id = ?
                """, (rs, row) -> new StoredRequest(node(rs.getString(1)), (ObjectNode) node(rs.getString(2))),
                SITE, PSMS, requestId);
    }

    boolean mayReapply(Permit revoked) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM reconciliation WHERE site_id = ? AND permit_id = ?
                    AND permit_revision = ? AND state_code = 'CLOSED' AND new_permit_allowed)
                """, Boolean.class, SITE, revoked.id(), revoked.revision()));
    }

    void recordReconciliation(Task task, ReconcileInput input, JsonNode raw, ObjectNode result, Instant now, String trace) {
        boolean ready = result.path("result").asText().equals("READY_FOR_REAPPLY");
        db.update("""
                INSERT INTO reconciliation (reconciliation_id, site_id, task_binding_id, permit_id, action_instance_id,
                    permit_revision, reason_code, physical_outcome, observed_occupancy_state, evidence_refs, reviewer_ids,
                    state_code, opened_at, closed_at, new_permit_allowed)
                VALUES (?, ?, CAST(? AS uuid), ?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb), ?, ?, ?, ?)
                """, result.path("reconciliation_id").asText(), SITE, task.bindingId(), input.permitId(), task.actionId(),
                input.permitRevision(), result.path("result").asText(), result.path("physical_outcome").asText(),
                result.path("observed_occupancy_state").toString(), result.path("evidence_refs").toString(),
                json(List.of(PSMS, SCS)).toString(), ready ? "CLOSED" : "OPEN", timestamp(now), ready ? timestamp(now) : null, ready);
        ObjectNode detail = result.deepCopy();
        detail.set("request_payload", raw);
        detail.set("result_payload", result);
        audit("RECOVERY_REVIEWED", task.id(), input.requestId(), PSMS, detail, now, trace);
    }

    List<Permit> issuedPermits() {
        return db.query(PERMITS + " AND p.state_code = 'ISSUED'", this::permitRow, SITE);
    }

    boolean hasIssuedPermit(String actionId) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM permit WHERE site_id = ? AND action_instance_id = ? AND state_code = 'ISSUED')
                """, Boolean.class, SITE, actionId));
    }

    boolean hasOtherIssuedPermit(String actionId) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM permit p JOIN action_instance a ON a.action_instance_id = p.action_instance_id
                    JOIN step_instance s ON s.step_instance_id = a.step_instance_id
                    JOIN task_binding t ON t.task_binding_id = s.task_binding_id
                    WHERE p.site_id = ? AND t.source_system = 'PSMS_SIMULATION'
                      AND p.action_instance_id <> ? AND p.state_code = 'ISSUED')
                """, Boolean.class, SITE, actionId));
    }

    boolean hasOtherUnreconciledPermit(String actionId) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM permit p JOIN action_instance a ON a.action_instance_id = p.action_instance_id
                    JOIN step_instance s ON s.step_instance_id = a.step_instance_id
                    JOIN task_binding t ON t.task_binding_id = s.task_binding_id
                    WHERE p.site_id = ? AND t.source_system = 'PSMS_SIMULATION'
                      AND p.action_instance_id <> ? AND p.state_code = 'REVOKED'
                      AND NOT EXISTS (SELECT 1 FROM reconciliation r WHERE r.site_id = p.site_id
                          AND r.permit_id = p.permit_id AND r.permit_revision = p.permit_revision
                          AND r.state_code = 'CLOSED' AND r.new_permit_allowed))
                """, Boolean.class, SITE, actionId));
    }

    List<JsonNode> zoneIntrusionRevocations() {
        return db.query("SELECT payload FROM " + com.bproject.safety.config.ScsDatabaseSchemas.interlockTable("event_outbox") + """

                WHERE site_id = ? AND recipient_source_id = ? AND message_type = 'PERMIT_REVOKED'
                  AND (payload -> 'reason_codes') @> CAST(? AS jsonb)
                ORDER BY created_at, message_id
                """, (rs, row) -> node(rs.getString(1)), SITE, PSMS, "[\"ZONE_OCCUPIED\"]");
    }

    JsonNode conditions(Permit permit) {
        return one("""
                SELECT COALESCE(m.payload -> 'conditions', a.fact_snapshot -> 'conditions') AS conditions
                FROM permit p JOIN assessment a ON a.assessment_id = p.assessment_id
                LEFT JOIN event_outbox m ON m.aggregate_id = p.permit_id AND m.aggregate_revision = p.permit_revision
                    AND m.recipient_source_id = ? AND m.message_type = 'PERMIT_REVOKED'
                WHERE p.permit_id = ? AND p.site_id = ?
                """, (rs, row) -> node(rs.getString("conditions")), PSMS, permit.id(), SITE).orElseThrow();
    }

    void revoke(Permit permit, String trigger, List<String> reasons, ObjectNode notice, Instant now) {
        int revision = permit.revision() + 1;
        db.update("""
                UPDATE permit SET state_code = 'REVOKED', permit_revision = ?, revoked_at = ?, revocation_reasons = CAST(? AS jsonb)
                WHERE permit_id = ?
                """, revision, timestamp(now), json(reasons).toString(), permit.id());
        db.update("UPDATE action_instance SET state_code = 'REVOKED' WHERE action_instance_id = ?", permit.actionId());
        db.update("""
                INSERT INTO permit_revocation (revocation_id, permit_id, permit_revision, trigger_type, reason_codes,
                    affected_scope, initiated_by, initiated_at)
                VALUES (CAST(? AS uuid), ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), ?, ?)
                """, id(), permit.id(), revision, trigger, json(reasons).toString(), notice.toString(), SCS, timestamp(now));
    }

    Optional<Fact> newestFact(String signal) {
        return one("""
                SELECT f.event_id, f.source_session_id, f.seq, f.value, f.ts_event, f.quality_code, d.max_age_ms,
                    f.ts_ingest, COALESCE(f.raw_payload ->> 'fact_type', 'MEASURED') AS fact_type
                FROM fact_inbox f JOIN signal_definition d ON d.signal_definition_id = f.signal_definition_id
                WHERE f.site_id = ? AND f.source_id = ? AND f.signal_key = ? AND d.enabled
                  AND f.simulated AND NOT f.cached AND f.accept_status = 'ACCEPTED'
                ORDER BY f.ts_event DESC, f.ts_ingest DESC, f.seq DESC, f.event_id DESC LIMIT 1
                """, (rs, row) -> new Fact(rs.getString(1), rs.getString(2), rs.getLong(3), node(rs.getString(4)),
                instant(rs, "ts_event"), rs.getString(6), rs.getInt(7), instant(rs, "ts_ingest"),
                FactType.valueOf(rs.getString("fact_type"))), SITE, FACILITY, signal);
    }

    Optional<StoredFact> factKey(FactInput event) {
        return one("""
                SELECT raw_payload, accept_status, reason_code FROM fact_inbox WHERE site_id = ? AND source_id = ?
                    AND (event_id = ? OR (stream_id = ? AND source_session_id = ? AND seq = ?))
                """, (rs, row) -> new StoredFact(node(rs.getString(1)), rs.getString(2), rs.getString(3)), SITE,
                FACILITY, event.eventId(), event.streamId(), event.sourceSessionId(), event.seq());
    }

    void recordFact(FactInput event, JsonNode raw, String status, String reason, Instant now, String trace) {
        int inserted = db.update("""
                INSERT INTO fact_inbox (event_id, site_id, source_id, signal_definition_id, stream_id, source_session_id,
                    seq, object_id, signal_key, ts_event, ts_ingest, quality_code, cached, simulated, value, raw_payload,
                    request_hash, accept_status, reason_code, trace_id)
                SELECT ?, d.site_id, ?, d.signal_definition_id, ?, ?, ?, d.object_id, d.signal_key, ?, ?, ?, ?, true,
                    CAST(? AS jsonb), CAST(? AS jsonb), ?, ?, ?, ?
                FROM signal_definition d WHERE d.site_id = ? AND d.authority_source_id = ? AND d.signal_key = ?
                    AND d.object_id = ? AND d.enabled AND d.signal_version = 'psms-sim-v1'
                """, event.eventId(), FACILITY, event.streamId(), event.sourceSessionId(), event.seq(),
                timestamp(event.tsEvent()), timestamp(now), event.qualityCode().name(), event.cached(), event.value().toString(),
                raw.toString(), hash(raw.toString()), status, reason, trace, SITE, FACILITY, event.signalKey(), event.objectId());
        if (inserted != 1) throw new IllegalStateException("仿真信号未登记 " + event.signalKey());
    }

    void audit(String code, String taskId, String requestId, String actor, ObjectNode detail, Instant now, String trace) {
        String eventId = id();
        long sequence = db.queryForObject("""
                SELECT COALESCE(MAX(CAST(detail ->> 'event_seq' AS bigint)), 0) + 1 FROM audit_event
                WHERE site_id = ? AND entity_type = 'PSMS_SIMULATION_TASK' AND entity_id = ?
                """, Long.class, SITE, taskId);
        detail.put("event_id", eventId);
        detail.put("event_seq", sequence);
        detail.put("event_type", code);
        detail.put("occurred_at", PsmsPermitService.time(now));
        if (trace != null) detail.put("trace_id", trace);
        db.update("""
                INSERT INTO audit_event (audit_event_id, site_id, actor_type, actor_id, action_code, entity_type, entity_id,
                    request_id, trace_id, event_hash, detail, occurred_at)
                VALUES (CAST(? AS uuid), ?, 'SERVICE', ?, ?, 'PSMS_SIMULATION_TASK', ?, ?, ?, ?, CAST(? AS jsonb), ?)
                """, eventId, SITE, actor, code, taskId, requestId, trace, hash(detail.toString()), detail.toString(), timestamp(now));
    }

    List<JsonNode> timeline(String taskId) {
        return db.query("""
                SELECT detail FROM audit_event WHERE site_id = ? AND entity_type = 'PSMS_SIMULATION_TASK' AND entity_id = ?
                ORDER BY occurred_at, CAST(detail ->> 'event_seq' AS bigint), audit_event_id
                """, (rs, row) -> {
                    ObjectNode detail = (ObjectNode) node(rs.getString(1));
                    detail.remove(List.of("request_payload", "result_payload"));
                    return detail;
                }, SITE, taskId);
    }

    Optional<WarehouseSpan> lastWarehouseLocation(String spanKey, String location) {
        return one("""
                SELECT detail FROM audit_event WHERE site_id = ? AND entity_type = 'PSMS_SIMULATION_TASK'
                    AND entity_id = ? AND action_code = 'WMS_SPAN_OBSERVED' AND detail ->> 'location_code' = ?
                ORDER BY CAST(detail ->> 'event_seq' AS bigint) DESC LIMIT 1
                """, (rs, row) -> {
            JsonNode detail = node(rs.getString(1));
            return new WarehouseSpan(detail.path("stock_revision").longValue(), detail.path("isolated").booleanValue(),
                    Instant.parse(detail.path("sampled_at").asText()), Instant.parse(detail.path("isolated_at").asText()));
        }, SITE, spanKey, location);
    }

    boolean otherWarehouseLocationIsolated(String spanKey, String location) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM (
                    SELECT detail ->> 'isolated' AS isolated,
                        row_number() OVER (PARTITION BY detail ->> 'location_code'
                          ORDER BY CAST(detail ->> 'event_seq' AS bigint) DESC) AS latest
                    FROM audit_event WHERE site_id = ? AND entity_type = 'PSMS_SIMULATION_TASK'
                        AND entity_id = ? AND action_code = 'WMS_SPAN_OBSERVED' AND detail ->> 'location_code' <> ?
                ) observations WHERE latest = 1 AND isolated = 'true')
                """, Boolean.class, SITE, spanKey, location));
    }

    void recordWarehouseLocation(String spanKey, String span, String location, long revision, boolean isolated,
                                 Instant sampledAt, Instant isolatedAt, Instant now, String trace) {
        ObjectNode detail = mapper.createObjectNode().put("span_code", span).put("location_code", location)
                .put("stock_revision", revision).put("isolated", isolated)
                .put("sampled_at", PsmsPermitService.time(sampledAt)).put("isolated_at", PsmsPermitService.time(isolatedAt));
        audit("WMS_SPAN_OBSERVED", spanKey, null, "WMS", detail, now, trace);
    }

    record WarehouseSpan(long revision, boolean isolated, Instant sampledAt, Instant isolatedAt) {}

    <T> Optional<T> one(String sql, RowMapper<T> row, Object... args) {
        return db.query(sql, row, args).stream().findFirst();
    }

    JsonNode node(String json) {
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid JSON in the interlock store", e);
        }
    }

    JsonNode json(Object value) {
        return mapper.valueToTree(value);
    }

    private Permit permitRow(ResultSet rs, int row) throws SQLException {
        String reasons = rs.getString("revocation_reasons");
        return new Permit(rs.getString("permit_id"), rs.getInt("permit_revision"), rs.getLong("site_epoch"),
                rs.getString("state_code"), rs.getString("task_id"), rs.getInt("task_revision"),
                rs.getString("action_instance_id"), instant(rs, "issued_at"), instant(rs, "valid_until"),
                instant(rs, "revoked_at"), reasons == null ? json(List.of()) : node(reasons));
    }

    static Instant instant(ResultSet rs, String field) throws SQLException {
        Timestamp value = rs.getTimestamp(field);
        return value == null ? null : value.toInstant();
    }

    static Timestamp timestamp(Instant value) { return Timestamp.from(value); }

    static String id() { return UUID.randomUUID().toString(); }

    static String hash(String content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    record Task(String bindingId, String id, int revision, JsonNode body, String actionId, String actionState) {}
    record Permit(String id, int revision, long epoch, String state, String taskId, int taskRevision, String actionId,
                  Instant issuedAt, Instant validUntil, Instant revokedAt, JsonNode reasons) {}
    record StoredRequest(JsonNode body, ObjectNode response) {}
    record Fact(String eventId, String sessionId, long seq, JsonNode value, Instant sourceTime, String quality, int maxAgeMs,
                Instant ingestTime, FactType factType) {}
    record StoredFact(JsonNode body, String status, String reason) {}
}
