package com.bproject.safety.module.interlock;

import static com.bproject.safety.module.interlock.PsmsPilotProtocol.*;
import static com.bproject.safety.module.interlock.PsmsPilotStore.*;

import com.bproject.safety.common.error.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.scheduling.annotation.Scheduled;

final class PsmsPermitService {
    private static final DateTimeFormatter UTC_MILLIS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private static final String TARGET = "SIM-STEEL-BAY-07";
    private static final String DEFAULT_SPAN = "SIM-SPAN-01";
    private static final String DEFAULT_LOCATION = "SIM-LOC-01-01";
    private final PsmsPilotStore store;
    private final PsmsPilotOutbox outbox;
    private final PilotWmsClient wms;
    private final PilotWmsChecks warehouse;
    private final Clock clock;

    PsmsPermitService(PsmsPilotStore store, PsmsPilotOutbox outbox, PilotWmsClient wms, Clock clock) {
        this.store = store;
        this.outbox = outbox;
        this.wms = wms;
        this.warehouse = new PilotWmsChecks(store);
        this.clock = clock;
    }

    ObjectNode register(String taskId, TaskInput input, JsonNode raw, String trace) {
        if (input.taskId() != null && !taskId.equals(input.taskId())) throw ApiException.badRequest("路径与报文工单号不一致");
        verifyTaskScope(input);
        return store.transaction(() -> {
            Instant now = now();
            Task previous = store.currentTask(taskId).orElse(null);
            if (previous != null) {
                if (input.taskRevision() < previous.revision()) throw ApiException.conflict("工单版次已过期");
                if (input.taskRevision() == previous.revision()) {
                    if (!previous.body().equals(raw)) throw ApiException.conflict("同一工单版次的内容已变更");
                    return taskResponse(previous);
                }
            }
            if (store.usedZoneSignal(input.zoneStateSignal().signalId())) throw ApiException.conflict("围栏信号编号已使用");
            if (previous != null) {
                for (Permit permit : store.issuedPermits()) {
                    if (permit.actionId().equals(previous.actionId())) revoke(permit, "TASK_CHANGE",
                            List.of("TASK_REVISION_CHANGED"), List.of(), now, trace);
                }
                store.supersede(previous);
            }
            Task task = store.register(taskId, input, raw, previous, now);
            ObjectNode response = taskResponse(task);
            store.audit("TASK_REGISTERED", taskId, input.zoneStateSignal().signalId(), PSMS, response.deepCopy(), now, trace);
            return response;
        });
    }

    ObjectNode request(PermitInput request, JsonNode raw, String trace) {
        if (request.sourceId() != null && !PSMS.equals(request.sourceId())) throw forbidden();
        WarehouseRead warehouseRead = null;
        if (wms.configured()) {
            Task candidate = store.transaction(() -> {
                if (store.request(request.requestId()).isPresent()) return null;
                Task task = task(request.taskId());
                validateAction(request, task);
                return task;
            });
            warehouseRead = readWarehouse(candidate, trace);
        }
        WarehouseRead reading = warehouseRead;
        return store.transaction(() -> {
            Instant now = now();
            var duplicate = store.request(request.requestId());
            if (duplicate.isPresent()) {
                if (!duplicate.get().body().equals(raw)) throw ApiException.conflict("许可申请编号对应的内容已变更");
                refresh(now, trace);
                return withCurrentState(duplicate.get().response());
            }
            Task task = task(request.taskId());
            validateAction(request, task);
            refresh(now, trace);
            List<ObjectNode> conditions = new ArrayList<>(evaluate(task, now));
            addWarehouse(conditions, task, reading, now, trace);
            if (request.predecessorReceiptIds() != null && !request.predecessorReceiptIds().isEmpty()) {
                conditions.add(condition("PREDECESSOR_RECEIPTS", task.actionId(), "UNKNOWN", "PREDECESSOR_EVIDENCE_UNAVAILABLE"));
            }
            if (store.hasIssuedPermit(task.actionId())) {
                conditions.add(condition("ACTIVE_PERMIT", task.actionId(), "FAIL", "ACTIVE_PERMIT_EXISTS"));
            } else if (store.hasOtherIssuedPermit(task.actionId()) || store.hasOtherUnreconciledPermit(task.actionId())) {
                conditions.add(condition("DOOR_RESERVATION", DOOR, "FAIL", "RESOURCE_CONFLICT"));
            } else if (store.currentTask(task.id()).orElseThrow().actionState().equals("REVOKED")) {
                var reviewed = store.lastRevoked(task.actionId()).filter(store::mayReapply);
                if (reviewed.isEmpty()) {
                    conditions.add(condition("RECOVERY_REVIEW", task.actionId(), "FAIL", "RECOVERY_REQUIRED"));
                } else {
                    conditions.add(signal(STOPPED_SIGNAL, "BRIDGE_STOPPED", DEVICE, "BRIDGE_NOT_STOPPED", now));
                }
            }
            String assessment = id();
            String requestKey = id();
            ObjectNode response = assessment(task, request, assessment, conditions);
            boolean pass = response.path("decision").asText().equals("PASS");
            if (pass) {
                String permitId = "permit-" + id();
                response.put("permit_id", permitId).put("permit_revision", 1).put("site_epoch", store.epoch())
                        .put("executor_source_id", EXECUTOR).put("issued_at", time(now))
                        .put("valid_until", time(now.plusSeconds(120))).put("issue_message_id", issueMessage(permitId));
                response.set("continuous_check_requirements", store.json(CONTINUOUS));
            }
            store.recordAssessment(requestKey, assessment, request, raw, response, conditions, now);
            store.audit("PERMIT_ASSESSED", task.id(), request.requestId(), SCS, response.deepCopy(), now, trace);
            if (pass) {
                String permitId = response.path("permit_id").asText();
                store.issue(permitId, task, requestKey, assessment, response.path("site_epoch").asLong(), now, now.plusSeconds(120));
                ObjectNode issue = taskScope(task).put("message_id", issueMessage(permitId))
                        .put("permit_id", permitId).put("permit_revision", 1);
                outbox.enqueue(issueMessage(permitId), permitId, 1, "PERMIT_ISSUED", issue, now);
            }
            return withCurrentState(response);
        });
    }

    ObjectNode lookupPermit(String permitId, String trace) {
        return store.transaction(() -> {
            Permit permit = permit(permitId);
            refresh(now(), trace);
            return permitView(permit(permit.id()));
        });
    }

    ObjectNode timeline(String taskId, String trace, boolean includePsms) {
        ObjectNode timeline = store.transaction(() -> {
            Task task = task(taskId);
            refresh(now(), trace);
            ObjectNode result = taskScope(task);
            result.set("events", store.json(store.timeline(taskId)));
            return result;
        });
        if (includePsms) {
            JsonNode external = outbox.psmsTimeline(taskId, timeline.path("task_revision").asInt(), trace);
            timeline.set("psms_timeline", external);
            timeline.put("psms_timeline_status", external.isNull() ? "UNAVAILABLE" : "MATCHED");
        }
        return timeline;
    }

    ObjectNode monitor(String taskId) {
        return store.transaction(() -> {
            Task task = task(taskId);
            var events = store.timeline(taskId);
            var permits = new java.util.LinkedHashSet<String>();
            for (JsonNode event : events) {
                if (event.path("permit_id").isTextual()) permits.add(event.path("permit_id").asText());
            }
            ObjectNode result = taskScope(task).put("work_step", "G-06").put("action_state", task.actionState());
            result.set("events", store.json(events));
            var views = result.putArray("permits");
            for (String id : permits) {
                store.permit(id).filter(p -> taskId.equals(p.taskId())).map(this::permitView).ifPresent(views::add);
            }
            Instant sampled = now();
            var live = result.putArray("current_conditions");
            live.addAll(evaluate(task, sampled));
            live.add(signal(STOPPED_SIGNAL, "BRIDGE_STOPPED", DEVICE, "BRIDGE_NOT_STOPPED", sampled));
            result.put("observed_at", time(sampled));
            return result;
        });
    }

    ObjectNode recordedTimeline(String taskId, int revision, String trace) {
        ObjectNode result = scope().put("task_id", taskId).put("task_revision", revision).put("trace_id", trace);
        var events = store.transaction(() -> store.timeline(taskId).stream()
                .filter(event -> event.path("task_revision").asInt(-1) == revision).toList());
        result.set("events", store.json(events));
        JsonNode external = outbox.psmsTimeline(taskId, revision, trace);
        result.set("psms_timeline", external);
        result.put("psms_timeline_status", external.isNull() ? "UNAVAILABLE" : "MATCHED");
        return result;
    }

    ObjectNode reconcile(ReconcileInput input, JsonNode raw, String trace) {
        boolean hasPermit = input.permitId() != null && !input.permitId().isBlank();
        boolean hasAssessment = input.assessmentId() != null && !input.assessmentId().isBlank();
        if (hasPermit == hasAssessment || hasPermit != (input.permitRevision() != null)) {
            throw ApiException.badRequest("传入许可及版次，或传入未签发的评估编号");
        }
        if (hasAssessment && !input.assessmentId().matches("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) {
            throw ApiException.badRequest("评估编号格式不正确");
        }
        WarehouseRead reading = wms.configured() ? readWarehouse(store.transaction(() -> {
            if (store.reconciliation(input.requestId()).isPresent()) return null;
            return store.taskRevision(input.taskId(), input.taskRevision()).orElse(null);
        }), trace) : null;
        return store.transaction(() -> {
            var duplicate = store.reconciliation(input.requestId());
            if (duplicate.isPresent()) {
                if (!duplicate.get().body().equals(raw)) throw ApiException.conflict("同一对账请求编号的内容已变更");
                return duplicate.get().response();
            }
            Instant now = now();
            refresh(now, trace);
            Task currentTask = task(input.taskId());
            Task task = hasPermit && currentTask.revision() != input.taskRevision()
                    ? store.taskRevision(input.taskId(), input.taskRevision())
                            .orElseThrow(() -> ApiException.conflict("对账工单版次不存在"))
                    : currentTask;
            if (task.revision() != input.taskRevision() || !task.actionId().equals(input.actionInstanceId())) {
                throw ApiException.conflict("对账工单版次或动作与原记录不符");
            }
            var revoked = store.lastRevoked(task.actionId());
            if (hasPermit) {
                if (revoked.isEmpty() || !revoked.get().id().equals(input.permitId())
                        || revoked.get().revision() != input.permitRevision()) {
                    throw ApiException.conflict("对账须对应本动作最近一次撤回的许可及版次");
                }
            } else if (task.actionState().equals("REVOKED") || store.blockedAssessment(input.assessmentId(), task.actionId()).isEmpty()) {
                throw ApiException.conflict("对账须对应本动作的未签发评估或最近撤回许可");
            }
            List<ObjectNode> conditions = new ArrayList<>(evaluate(task, now));
            addWarehouse(conditions, task, reading, now, trace);
            ObjectNode stoppedCheck = null;
            if (hasPermit) {
                Instant revokedAt = revoked.orElseThrow().revokedAt();
                stoppedCheck = signal(STOPPED_SIGNAL, "BRIDGE_STOPPED", DEVICE, "BRIDGE_NOT_STOPPED", now);
                conditions.add(stoppedCheck);
                for (ObjectNode check : conditions) {
                    if ("PASS".equals(check.path("result").asText()) && check.hasNonNull("ts_event")
                            && !Instant.parse(check.path("ts_event").asText()).isAfter(revokedAt)) {
                        check.put("result", "UNKNOWN").put("reason_code", "POST_REVOCATION_EVIDENCE_REQUIRED");
                    }
                }
            }
            boolean stopped = stoppedCheck != null && stoppedCheck.path("result").asText().equals("PASS");
            if (store.hasIssuedPermit(task.actionId()) || store.hasOtherIssuedPermit(task.actionId())) {
                conditions.add(condition("DOOR_RESERVATION", DOOR, "FAIL", "RESOURCE_CONFLICT"));
            }
            boolean blocked = conditions.stream().anyMatch(check -> check.path("result").asText().equals("FAIL"));
            boolean pending = conditions.stream().anyMatch(check -> check.path("result").asText().equals("UNKNOWN"));
            String result = input.checkType() == CheckType.EXCEPTION_CHECK ? "EXCEPTION_RECORDED"
                    : blocked ? "BLOCKED" : pending ? "PENDING_VERIFICATION" : "READY_FOR_REAPPLY";
            ObjectNode observed = clearance(conditions);
            String outcome = observed.path("result").asText().equals("FAIL") ? "OCCUPANCY_RETAINED"
                    : stopped ? "STOPPED" : hasPermit ? "UNKNOWN" : "NOT_STARTED";
            ObjectNode response = taskScope(task).put("request_id", input.requestId()).put("reconciliation_id", id())
                    .put("check_type", input.checkType().name()).put("result", result).put("physical_outcome", outcome)
                    .put("permit_id", input.permitId()).put("assessment_id", input.assessmentId());
            if (hasPermit) response.put("permit_revision", input.permitRevision());
            response.set("observed_occupancy_state", observed);
            response.putArray("conditions").addAll(conditions);
            response.set("blocking_reasons", store.json(reasons(conditions)));
            response.set("evidence_refs", store.json(conditions.stream().map(check -> check.path("evidence_ref").asText(null))
                    .filter(Objects::nonNull).distinct().toList()));
            store.recordReconciliation(task, input, raw, response, now, trace);
            return response;
        });
    }

    ObjectNode acknowledge(AckInput ack, JsonNode raw, String trace) {
        return store.transaction(() -> outbox.acknowledge(ack, raw, now(), trace));
    }

    ObjectNode reportFacts(FactsInput input, JsonNode raw, String trace) {
        return store.transaction(() -> {
            Instant now = now();
            var results = JsonNodeFactory.instance.arrayNode();
            for (int i = 0; i < input.events().size(); i++) {
                results.add(report(input.events().get(i), raw.path("events").get(i), now, trace));
            }
            refresh(now, trace);
            ObjectNode response = scope();
            response.set("results", results);
            return response;
        });
    }

    @Scheduled(fixedRate = 2_000)
    public void checkPermitsAndDeliver() {
        List<Permit> warehousePermits = store.transaction(() -> {
            refresh(now(), null);
            return wms.configured() ? store.issuedPermits() : List.of();
        });
        outbox.dispatch();
        for (Permit permit : warehousePermits) {
            Task task = store.transaction(() -> task(permit.taskId()));
            WarehouseRead reading = readWarehouse(task, null);
            store.transaction(() -> {
                Permit current = permit(permit.id());
                if ("ISSUED".equals(current.state()) && current.actionId().equals(task.actionId())) {
                    Instant now = now();
                    var conditions = new ArrayList<>(evaluate(task, now));
                    addWarehouse(conditions, task, reading, now, null);
                    List<String> reasons = reasons(conditions);
                    if (!reasons.isEmpty()) revoke(current, "RULE", reasons, conditions, now, null);
                }
                return null;
            });
        }
    }

    private ObjectNode report(FactInput event, JsonNode raw, Instant now, String trace) {
        String expectedObject = switch (event.signalKey()) {
            case DOOR_SIGNAL -> DOOR;
            case CLEAR_SIGNAL -> FENCE;
            case STOPPED_SIGNAL -> DEVICE;
            default -> {
                if (!PilotCraneFeedback.supported(event.signalKey())) throw forbidden();
                yield CRANE;
            }
        };
        if (!SITE.equals(event.siteId()) || !FACILITY.equals(event.sourceId()) || !expectedObject.equals(event.objectId())
                || !event.signalKey().equals(event.streamId()) || !event.simulated()) throw forbidden();
        if (!PilotCraneFeedback.validValue(event) || event.tsEvent().isAfter(now.plusMillis(500))) {
            throw ApiException.badRequest("模拟信号值的类型或源时间不合法");
        }
        var duplicate = store.factKey(event);
        if (duplicate.isPresent()) {
            if (!duplicate.get().body().equals(raw)) throw ApiException.conflict("采集事件编号或序号对应的内容已变更");
            return factResult(event.eventId(), duplicate.get().status(), duplicate.get().reason()).put("duplicate", true);
        }
        var previous = store.newestFact(event.signalKey());
        String status = "ACCEPTED";
        String reason = null;
        if (event.cached()) {
            status = "QUARANTINED";
            reason = "CACHED_REPLAY";
        } else if (previous.isPresent() && (event.tsEvent().isBefore(previous.get().sourceTime())
                || (previous.get().sessionId().equals(event.sourceSessionId()) && event.seq() <= previous.get().seq()))) {
            status = "OUT_OF_ORDER";
            reason = "OUT_OF_ORDER";
        }
        store.recordFact(event, raw, status, reason, now, trace);
        return factResult(event.eventId(), status, reason).put("duplicate", false);
    }

    private List<ObjectNode> evaluate(Task task, Instant now) {
        boolean enabled = task.body().path("zone_state_signal").path("operation").asText().equals("ENABLE");
        ObjectNode fence = condition("FENCE_ENABLED", FENCE, enabled ? "PASS" : "FAIL", enabled ? null : "FENCE_DISABLED");
        fence.put("observed", enabled);
        return List.of(fence, signal(DOOR_SIGNAL, "DOOR_OPEN_LIMIT", DOOR, "DOOR_NOT_OPEN", now),
                signal(CLEAR_SIGNAL, "ZONE_CLEAR", FENCE, "ZONE_OCCUPIED", now));
    }

    private WarehouseRead readWarehouse(Task task, String trace) {
        if (task == null) return null;
        String span = task.body().path("span_code").asText(DEFAULT_SPAN);
        String location = task.body().path("location_code").asText(DEFAULT_LOCATION);
        return new WarehouseRead(task.actionId(), span, location, wms.steel(task.id(), span, location, "INBOUND", trace));
    }

    private void addWarehouse(List<ObjectNode> conditions, Task task, WarehouseRead reading, Instant now, String trace) {
        if (reading == null || !reading.actionId().equals(task.actionId())) {
            conditions.add(PilotWmsChecks.unknown("WMS_STEEL_LOCATION", DOOR,
                    wms.configured() ? "WMS_OBSERVATION_MISSING" : "WMS_NOT_CONFIGURED"));
            return;
        }
        conditions.add(warehouse.steel(reading.reading(), reading.span(), reading.location(), "INBOUND",
                task.body(), clearance(conditions), now, trace));
    }

    private static ObjectNode clearance(List<ObjectNode> conditions) {
        return conditions.stream().filter(check -> "ZONE_CLEAR".equals(check.path("condition_key").asText()))
                .findFirst().orElseThrow();
    }

    private record WarehouseRead(String actionId, String span, String location, PilotWmsClient.Reading reading) {}

    private ObjectNode signal(String key, String name, String objectId, String blockedReason, Instant now) {
        var latest = store.newestFact(key);
        if (latest.isEmpty()) {
            return condition(name, objectId, "UNKNOWN", "SIGNAL_MISSING").put("quality_code", "UNCERTAIN");
        }
        Fact fact = latest.get();
        String quality = fact.quality();
        String result = "UNKNOWN";
        String reason = "SIGNAL_UNCERTAIN";
        if (fact.factType() == FactType.COMMAND_ONLY) {
            quality = "UNCERTAIN";
            reason = "COMMAND_WITHOUT_PHYSICAL_FEEDBACK";
        } else if (fact.sourceTime().isAfter(now)) {
            quality = "UNCERTAIN";
            reason = "SOURCE_CLOCK_AHEAD";
        } else if (!now.isBefore(fact.sourceTime().plusMillis(fact.maxAgeMs())) || quality.equals("STALE")) {
            quality = "STALE";
            reason = "SIGNAL_STALE";
        } else if (quality.equals("GOOD")) {
            boolean valid = fact.value().booleanValue();
            result = valid ? "PASS" : "FAIL";
            reason = valid ? null : blockedReason;
        } else if (quality.equals("BAD")) {
            reason = "SIGNAL_BAD";
        }
        ObjectNode condition = condition(name, objectId, result, reason).put("quality_code", quality)
                .put("source_id", FACILITY).put("ts_event", time(fact.sourceTime())).put("evidence_ref", fact.eventId());
        condition.set("observed", fact.value());
        return condition;
    }

    private void refresh(Instant now, String trace) {
        for (Permit permit : store.issuedPermits()) {
            if (!now.isBefore(permit.validUntil())) {
                store.db.update("UPDATE permit SET state_code = 'EXPIRED', expired_at = ? WHERE permit_id = ?", timestamp(now), permit.id());
                store.audit("PERMIT_EXPIRED", permit.taskId(), permit.id(), SCS, permitView(permit(permit.id())), now, trace);
                continue;
            }
            Task task = task(permit.taskId());
            List<ObjectNode> conditions = new ArrayList<>(evaluate(task, now));
            if (!wms.configured()) addWarehouse(conditions, task, null, now, trace);
            List<String> reasons = reasons(conditions);
            if (!reasons.isEmpty()) revoke(permit, "RULE", reasons, conditions, now, trace);
        }
    }

    private void revoke(Permit permit, String trigger, List<String> reasons, List<ObjectNode> conditions, Instant now, String trace) {
        String messageId = revocationMessage(permit.id(), permit.revision() + 1);
        ObjectNode notice = scope().put("message_id", messageId).put("task_id", permit.taskId()).put("task_revision", permit.taskRevision())
                .put("action_instance_id", permit.actionId()).put("permit_id", permit.id()).put("permit_revision", permit.revision() + 1)
                .put("previous_permit_revision", permit.revision()).put("permit_state", "REVOKED").put("revoked_at", time(now))
                .put("trace_id", trace == null ? id() : trace);
        notice.set("reason_codes", store.json(reasons));
        notice.set("conditions", store.json(conditions));
        store.revoke(permit, trigger, reasons, notice, now);
        outbox.enqueue(messageId, permit.id(), permit.revision() + 1, "PERMIT_REVOKED", notice, now);
        store.audit("PERMIT_REVOKED", permit.taskId(), messageId, SCS, notice.deepCopy(), now, notice.path("trace_id").asText());
    }

    private ObjectNode assessment(Task task, PermitInput request, String assessment, List<ObjectNode> conditions) {
        boolean failed = conditions.stream().anyMatch(c -> c.path("result").asText().equals("FAIL"));
        boolean unknown = conditions.stream().anyMatch(c -> c.path("result").asText().equals("UNKNOWN"));
        String clearance = switch (clearance(conditions).path("result").asText()) {
            case "PASS" -> "CLEAR";
            case "FAIL" -> "OCCUPIED";
            default -> "UNKNOWN";
        };
        ObjectNode result = taskScope(task).put("source_id", PSMS).put("request_id", request.requestId())
                .put("assessment_id", assessment).put("decision", failed ? "HOLD" : unknown ? "UNKNOWN" : "PASS")
                .put("clearance_status", clearance).put("rule_version", RULE).put("parameter_version", PARAMETERS);
        ObjectNode qualities = JsonNodeFactory.instance.objectNode();
        for (ObjectNode condition : conditions) {
            if (condition.has("quality_code")) qualities.set(condition.path("condition_key").asText(), condition.path("quality_code"));
        }
        result.putNull("permit_id");
        result.putArray("conditions").addAll(conditions);
        result.set("blocking_reasons", store.json(reasons(conditions)));
        result.set("risk_results", JsonNodeFactory.instance.arrayNode());
        result.set("input_quality", qualities);
        return result;
    }

    private ObjectNode withCurrentState(ObjectNode response) {
        if (response.path("permit_id").isTextual()) {
            Permit permit = permit(response.path("permit_id").asText());
            response.put("permit_state", permit.state()).put("current_permit_revision", permit.revision());
            response.set("recipient_ack_status", acknowledgements(permit));
        }
        return response;
    }

    private ObjectNode permitView(Permit permit) {
        ObjectNode view = scope().put("permit_id", permit.id()).put("permit_revision", permit.revision())
                .put("site_epoch", permit.epoch()).put("permit_state", permit.state()).put("task_id", permit.taskId())
                .put("task_revision", permit.taskRevision()).put("action_instance_id", permit.actionId())
                .put("executor_source_id", EXECUTOR).put("issued_at", time(permit.issuedAt())).put("valid_until", time(permit.validUntil()))
                .put("issue_message_id", issueMessage(permit.id()));
        if (permit.revokedAt() != null) view.put("revoked_at", time(permit.revokedAt()));
        view.set("blocking_reasons", permit.reasons());
        view.set("conditions", store.conditions(permit));
        view.set("continuous_check_requirements", store.json(CONTINUOUS));
        view.set("recipient_ack_status", acknowledgements(permit));
        return view;
    }

    private ObjectNode acknowledgements(Permit permit) {
        ObjectNode result = JsonNodeFactory.instance.objectNode().put("issue", outbox.ackType(issueMessage(permit.id())));
        if (permit.state().equals("REVOKED")) {
            result.put("revocation", outbox.ackType(revocationMessage(permit.id(), permit.revision())));
        }
        return result;
    }

    private static ObjectNode taskResponse(Task task) {
        JsonNode signal = task.body().path("zone_state_signal");
        ObjectNode fence = JsonNodeFactory.instance.objectNode().put("signal_id", signal.path("signal_id").asText())
                .put("zone_id", ZONE).put("fence_id", FENCE).put("operation", signal.path("operation").asText())
                .put("state", signal.path("operation").asText().equals("ENABLE") ? "ACTIVE" : "INACTIVE");
        ObjectNode result = taskScope(task).put("process_version", PROCESS).put("step_id", STEP).put("requested_action", ACTION);
        result.set("zone_state_signal", fence);
        return result;
    }

    private void verifyTaskScope(TaskInput input) {
        if (!ZONE.equals(input.zoneStateSignal().zoneId())) throw forbidden();
        if (!PROCESS.equals(input.processVersion()) || !STEP.equals(input.stepId()) || !input.deviceIds().equals(List.of(DEVICE))) {
            throw ApiException.badRequest("仿真工艺、关口或设备不在钢材首联场景内");
        }
        boolean bay = HANDOVER_POSITION.equals(input.bayId());
        boolean location = wms.configured() ? identifier(input.spanCode()) && identifier(input.locationCode())
                : DEFAULT_SPAN.equals(input.spanCode()) && DEFAULT_LOCATION.equals(input.locationCode());
        if (!(bay || location) || (input.bayId() != null && !bay)
                || ((input.spanCode() != null || input.locationCode() != null) && !location)) {
            throw ApiException.badRequest("钢材货位必须匹配模拟工单，跨号与货位须成对提供");
        }
    }

    private static boolean identifier(String value) {
        return value != null && value.matches("[A-Za-z0-9._-]{1,128}");
    }

    private static void validateAction(PermitInput request, Task task) {
        if (task.revision() != request.taskRevision()) throw ApiException.conflict("申请版次与当前工单版次不一致");
        if (!task.actionId().equals(request.actionInstanceId()) || !PROCESS.equals(request.processVersion())
                || !STEP.equals(request.stepId()) || !ACTION.equals(request.requestedAction())
                || !request.deviceIds().equals(List.of(DEVICE))) throw ApiException.conflict("申请与已登记动作或设备不一致");
        if ((request.sourceZoneId() != null && !ZONE.equals(request.sourceZoneId()))
                || (request.targetZoneId() != null && !TARGET.equals(request.targetZoneId()))
                || (request.routeOrDoorIds() != null && !request.routeOrDoorIds().equals(List.of(DOOR)))) throw forbidden();
    }

    private Task task(String taskId) { return store.currentTask(taskId).orElseThrow(() -> ApiException.notFound("工单不存在")); }
    private Permit permit(String permitId) { return store.permit(permitId).orElseThrow(() -> ApiException.notFound("许可不存在")); }
    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.MILLIS); }

    static String time(Instant value) { return UTC_MILLIS.format(value); }

    static ApiException forbidden() { return ApiException.forbidden("FORBIDDEN_ZONE_SCOPE", "服务身份或场站范围未授权"); }

    static ObjectNode scope() {
        return JsonNodeFactory.instance.objectNode().put("project_id", PROJECT).put("region_id", REGION)
                .put("site_id", SITE).put("zone_id", ZONE).put("simulated", true);
    }

    private static ObjectNode taskScope(Task task) {
        return scope().put("task_id", task.id()).put("task_revision", task.revision()).put("action_instance_id", task.actionId());
    }

    static ObjectNode condition(String key, String object, String result, String reason) {
        return JsonNodeFactory.instance.objectNode().put("condition_key", key).put("object_id", object)
                .put("required", true).put("expected", true).putNull("observed").put("result", result).put("reason_code", reason);
    }

    private static ObjectNode factResult(String eventId, String status, String reason) {
        return JsonNodeFactory.instance.objectNode().put("event_id", eventId).put("status", status).put("reason_code", reason);
    }

    private static List<String> reasons(List<ObjectNode> conditions) {
        return conditions.stream().map(condition -> condition.path("reason_code").asText(null)).filter(Objects::nonNull).distinct().toList();
    }

    private static String issueMessage(String permitId) { return permitId + ":issue"; }
    private static String revocationMessage(String permitId, int revision) { return permitId + ":revoke:" + revision; }
}
