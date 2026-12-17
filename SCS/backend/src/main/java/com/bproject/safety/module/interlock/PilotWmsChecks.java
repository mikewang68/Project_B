package com.bproject.safety.module.interlock;

import static com.bproject.safety.module.interlock.PsmsPermitService.condition;
import static com.bproject.safety.module.interlock.PsmsPermitService.time;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Set;

final class PilotWmsChecks {
    private static final String STEEL = "WMS_STEEL_LOCATION";
    private static final String SILO = "WMS_SILO_METERING";
    private static final Set<String> FLOW_STATES = Set.of("IDLE", "ACTIVE");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal REWEIGH_TOLERANCE = BigDecimal.valueOf(60);
    private static final Instant LATEST_SAMPLE = Instant.parse("9999-12-31T00:00:00Z");
    private final PsmsPilotStore store;

    PilotWmsChecks(PsmsPilotStore store) {
        this.store = store;
    }

    ObjectNode steel(PilotWmsClient.Reading reading, String span, String location, String direction,
                     JsonNode task, ObjectNode clearance, Instant now, String trace) {
        return steel(reading, span, location, direction, task, clearance, now, trace, "");
    }

    ObjectNode steel(PilotWmsClient.Reading reading, String span, String location, String direction,
                     JsonNode task, ObjectNode clearance, Instant now, String trace, String runScope) {
        if (reading.error() != null) return unknown(STEEL, location, reading.error());
        JsonNode body = reading.body();
        ObjectNode sample = sample(STEEL, location, body, "ts_event", "quality_code", now, 3_000, "WMS_STEEL_STALE");
        if (!passed(sample)) return sample;
        JsonNode revision = body.path("stock_revision");
        if (!positiveRevision(revision) || !bool(body, "inventory_in_progress") || !bool(body, "isolation_active")
                || !bool(body, "stock_frozen") || !body.has("lock")) return failure(sample, "UNKNOWN", "WMS_INVALID_RESPONSE");
        long version = revision.longValue();
        boolean isolated = body.path("inventory_in_progress").booleanValue() || body.path("isolation_active").booleanValue()
                || body.path("stock_frozen").booleanValue();
        String spanKey = "WMS-SPAN/" + PsmsPilotStore.hash(runScope + span);
        var prior = store.lastWarehouseLocation(spanKey, location);
        Instant sampledAt = instant(body.path("ts_event"));
        if (prior.isPresent() && (version < prior.get().revision()
                || sampledAt.isBefore(prior.get().sampledAt()))) {
            return failure(sample, "UNKNOWN", "WMS_STOCK_VERSION_REGRESSED");
        }
        boolean clearedInField = passed(clearance) && !clearance.path("ts_event").isMissingNode();
        if (!isolated && prior.isPresent() && prior.get().isolated()) {
            Instant clearanceAt = instant(clearance.path("ts_event"));
            isolated = version <= prior.get().revision() || !clearedInField || clearanceAt == null
                    || !clearanceAt.isAfter(prior.get().isolatedAt());
            if (isolated) return failure(sample, "FAIL", "WMS_SPAN_ISOLATION_RELEASE_PENDING");
        }
        if (prior.isEmpty() || version != prior.get().revision() || isolated != prior.get().isolated()
                || sampledAt.isAfter(prior.get().sampledAt())) {
            Instant isolatedAt = isolated && prior.isPresent() && prior.get().isolated() && version == prior.get().revision()
                    ? prior.get().isolatedAt() : sampledAt;
            store.recordWarehouseLocation(spanKey, span, location, version, isolated, sampledAt, isolatedAt, now, trace);
        }
        if (isolated || store.otherWarehouseLocationIsolated(spanKey, location)) {
            return failure(sample, "FAIL", "WMS_SPAN_ISOLATED");
        }

        BigDecimal remaining = quantity(body, "remaining_bearing_kg");
        if (remaining == null || blank(body, "batch_id")) return failure(sample, "UNKNOWN", "WMS_INVALID_RESPONSE");
        if (differentIfBound(task, body, "bay_id") || differentIfBound(task, body, "batch_id")) {
            return failure(sample, "FAIL", "WMS_LOCATION_OR_BATCH_MISMATCH");
        }
        BigDecimal load = quantity(task, "expected_load_kg");
        if (direction.equals("INBOUND") && (remaining.signum() == 0 || (load != null && remaining.compareTo(load) < 0))) {
            return failure(sample, "FAIL", "WMS_BEARING_LIMIT");
        }
        if (direction.equals("OUTBOUND") && !body.path("available_for_picking").isBoolean()) {
            return failure(sample, "UNKNOWN", "WMS_INVALID_RESPONSE");
        }
        if (direction.equals("OUTBOUND") && !body.path("available_for_picking").booleanValue()) {
            return failure(sample, "FAIL", "WMS_STEEL_NOT_PICKABLE");
        }
        JsonNode lock = body.path("lock");
        Instant until = instant(lock.path("valid_until"));
        if (!lock.isObject() || blank(lock, "lock_id") || !positiveRevision(lock.path("lock_revision")) || until == null
                || !"LOCKED".equals(lock.path("status").textValue()) || !direction.equals(lock.path("direction").textValue())
                || !now.isBefore(until) || differentIfBound(task, lock, "lock_id")
                || (lock.has("task_id") && !body.path("task_id").equals(lock.path("task_id")))) {
            return failure(sample, "FAIL", "WMS_STEEL_LOCK_INVALID");
        }
        sample.put("evidence_ref", lock.path("lock_id").textValue());
        sample.putObject("observed").put("span_code", span).put("location_code", location).put("stock_revision", version)
                .put("batch_id", body.path("batch_id").textValue()).put("remaining_bearing_kg", remaining)
                .put("lock_id", lock.path("lock_id").textValue()).put("lock_revision", lock.path("lock_revision").longValue())
                .put("valid_until", time(until));
        return sample;
    }

    ObjectNode silo(PilotWmsClient.Reading reading, String silo, MeteringCheck check, JsonNode task, Instant now) {
        if (reading.error() != null) return unknown(SILO, silo, reading.error());
        JsonNode body = reading.body();
        boolean weighing = check == MeteringCheck.LOADING || check == MeteringCheck.REWEIGH;
        String ts = weighing ? "weight_ts_event" : "level_ts_event";
        String quality = weighing ? "weight_quality_code" : "level_quality_code";
        var observed = sample(SILO, silo, body, fieldOr(body, ts, "ts_event"), fieldOr(body, quality, "quality_code"), now,
                weighing ? 1_000 : 5_000, weighing ? "WMS_WEIGHT_STALE" : "WMS_LEVEL_STALE");
        if (!passed(observed)) return observed;
        String top = body.path("top_feed_state").asText("");
        String bottom = body.path("bottom_discharge_state").asText("");
        if (!FLOW_STATES.contains(top) || !FLOW_STATES.contains(bottom)) return failure(observed, "UNKNOWN", "WMS_FLOW_UNKNOWN");
        if ((check == MeteringCheck.INBOUND ? bottom : top).equals("ACTIVE")) {
            return failure(observed, "FAIL", "WMS_SILO_DIRECTION_CONFLICT");
        }
        if (body.path("stock_frozen").asBoolean(false) || body.path("maintenance_active").asBoolean(false)) {
            return failure(observed, "FAIL", "WMS_SILO_ISOLATED");
        }
        ObjectNode values = observed.putObject("observed").put("top_feed_state", top).put("bottom_discharge_state", bottom);
        if (check == MeteringCheck.INBOUND || check == MeteringCheck.OUTBOUND_BOOKING) {
            BigDecimal inventory = quantity(body, "book_inventory_kg");
            BigDecimal level = quantity(body, "level_pct");
            if (inventory == null || level == null || level.compareTo(HUNDRED) > 0 || !bool(body, "silo_enabled")) {
                return failure(observed, "UNKNOWN", "WMS_INVALID_RESPONSE");
            }
            if (!body.path("silo_enabled").booleanValue()) return failure(observed, "FAIL", "WMS_SILO_DISABLED");
            values.put("level_pct", level).put("book_inventory_kg", inventory);
            if (check == MeteringCheck.INBOUND) {
                BigDecimal capacity = quantity(body, "available_capacity_kg");
                BigDecimal expected = quantity(body, "incoming_expected_kg");
                if (capacity == null || expected == null || expected.signum() == 0) {
                    return failure(observed, "UNKNOWN", "WMS_INVALID_RESPONSE");
                }
                values.put("available_capacity_kg", capacity).put("incoming_expected_kg", expected);
                BigDecimal taskLoad = quantity(task, "expected_load_kg");
                if (capacity.compareTo(expected) < 0 || level.compareTo(HUNDRED) >= 0) {
                    return failure(observed, "FAIL", "WMS_SILO_CAPACITY_INSUFFICIENT");
                }
                if (taskLoad != null && expected.compareTo(taskLoad) != 0) {
                    return failure(observed, "FAIL", "WMS_INCOMING_QUANTITY_MISMATCH");
                }
            } else {
                BigDecimal target = quantity(task, "target_qty_kg");
                if (target == null || target.signum() == 0) return failure(observed, "UNKNOWN", "WMS_TARGET_MISSING");
                if (inventory.compareTo(target) < 0) return failure(observed, "FAIL", "WMS_INVENTORY_INSUFFICIENT");
            }
            return observed;
        }

        BigDecimal loaded = quantity(body, "loaded_qty_kg");
        BigDecimal tare = quantity(body, "tare_weight_kg");
        BigDecimal target = quantity(body, "target_qty_kg");
        BigDecimal expectedTare = quantity(task, "tare_weight_kg");
        BigDecimal expectedTarget = quantity(task, "target_qty_kg");
        if ((check == MeteringCheck.LOADING && body.has("meter_valid") && !body.path("meter_valid").isBoolean())
                || (check == MeteringCheck.LOADING && !body.path("meter_valid").asBoolean(true))
                || !validTicket(body, "tare", now)) {
            return failure(observed, "UNKNOWN", "WMS_WEIGHT_QUALITY_UNCERTAIN");
        }
        if (loaded == null || tare == null || tare.signum() == 0 || target == null || target.signum() == 0
                || expectedTare == null || expectedTarget == null || blank(body, "tare_ticket_id") || blank(task, "tare_ticket_id")) {
            return failure(observed, "UNKNOWN", "WMS_WEIGHT_EVIDENCE_MISSING");
        }
        if (differentIfBound(task, body, "tare_ticket_id") || tare.compareTo(expectedTare) != 0 || target.compareTo(expectedTarget) != 0) {
            return failure(observed, "FAIL", "WMS_WEIGHT_TICKET_MISMATCH");
        }
        BigDecimal measuredLoad = quantity(task, "measured_loaded_qty_kg");
        if (measuredLoad != null && measuredLoad.compareTo(loaded) != 0) {
            return failure(observed, "FAIL", "WMS_LOADING_QUANTITY_MISMATCH");
        }
        values.put("loaded_qty_kg", loaded).put("target_qty_kg", target).put("tare_weight_kg", tare)
                .put("tare_ticket_id", body.path("tare_ticket_id").textValue());
        observed.put("evidence_ref", body.path("tare_ticket_id").textValue());
        if (check == MeteringCheck.REWEIGH) {
            BigDecimal gross = quantity(body, "gross_weight_kg");
            BigDecimal net = quantity(body, "vehicle_net_kg");
            if (gross == null || net == null || blank(body, "gross_ticket_id") || !validTicket(body, "gross", now)) {
                return failure(observed, "UNKNOWN", "WMS_WEIGHT_EVIDENCE_MISSING");
            }
            BigDecimal expectedGross = quantity(task, "gross_weight_kg");
            if (differentIfBound(task, body, "gross_ticket_id") || gross.subtract(tare).compareTo(net) != 0
                    || (expectedGross != null && expectedGross.compareTo(gross) != 0)
                    || net.subtract(loaded).abs().compareTo(REWEIGH_TOLERANCE) > 0
                    || net.subtract(target).abs().compareTo(REWEIGH_TOLERANCE) > 0) {
                return failure(observed, "FAIL", "WMS_REWEIGH_MISMATCH");
            }
            values.put("gross_weight_kg", gross).put("vehicle_net_kg", net).put("gross_ticket_id", body.path("gross_ticket_id").textValue());
            observed.put("evidence_ref", body.path("gross_ticket_id").textValue());
        }
        return observed;
    }

    enum MeteringCheck { INBOUND, OUTBOUND_BOOKING, LOADING, REWEIGH }

    private static ObjectNode sample(String key, String object, JsonNode body, String timestamp, String quality,
                                     Instant now, long maxAgeMs, String staleReason) {
        Instant sampled = instant(body.path(timestamp));
        if (sampled == null || sampled.isAfter(now)) return unknown(key, object, "WMS_SAMPLE_TIME_INVALID");
        ObjectNode evidence = condition(key, object, "PASS", null).put("ts_event", time(sampled))
                .put("quality_code", "GOOD").put("source_id", "WMS");
        if (sampled.plusMillis(maxAgeMs).isBefore(now) || "STALE".equals(body.path(quality).textValue())) {
            return failure(evidence.put("quality_code", "STALE"), "UNKNOWN", staleReason);
        }
        if (!"GOOD".equals(body.path(quality).textValue()) || (body.has("quality_code")
                && !"GOOD".equals(body.path("quality_code").textValue()))) {
            return failure(evidence.put("quality_code", "UNCERTAIN"), "UNKNOWN", "WMS_QUALITY_UNCERTAIN");
        }
        if (!blank(body, "evidence_ref")) evidence.put("evidence_ref", body.path("evidence_ref").textValue());
        return evidence;
    }

    static ObjectNode unknown(String key, String object, String reason) {
        return condition(key, object, "UNKNOWN", reason).put("source_id", "WMS").put("quality_code", "UNCERTAIN");
    }

    private static boolean passed(JsonNode check) { return "PASS".equals(check.path("result").textValue()); }
    private static ObjectNode failure(ObjectNode check, String result, String reason) {
        return check.put("result", result).put("reason_code", reason);
    }
    private static boolean bool(JsonNode node, String key) { return node.path(key).isBoolean(); }
    private static boolean blank(JsonNode node, String key) {
        String value = node.path(key).textValue();
        return value == null || value.isBlank() || value.length() > 128;
    }
    private static boolean differentIfBound(JsonNode expected, JsonNode observed, String key) {
        return expected.hasNonNull(key) && !expected.path(key).equals(observed.path(key));
    }
    private static String fieldOr(JsonNode body, String field, String fallback) { return body.has(field) ? field : fallback; }
    private static boolean positiveRevision(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0;
    }
    private static BigDecimal quantity(JsonNode body, String field) {
        JsonNode value = body.path(field);
        if (!value.isNumber() || !Double.isFinite(value.doubleValue())) return null;
        BigDecimal quantity = value.decimalValue();
        if (quantity.signum() < 0) return null;
        // Match the number stored in the JSONB snapshot so a retry returns the same evidence.
        BigDecimal normalized = quantity.stripTrailingZeros();
        return normalized.scale() < 0 ? normalized.setScale(0) : normalized;
    }
    private static boolean validTicket(JsonNode body, String type, Instant now) {
        String stamp = type + "_ts_event";
        String quality = type + "_quality_code";
        Instant sampled = instant(body.path(stamp));
        return sampled != null && !sampled.isAfter(now) && "GOOD".equals(body.path(quality).textValue());
    }
    private static Instant instant(JsonNode node) {
        if (!node.isTextual() || node.textValue().length() > 40) return null;
        try {
            Instant instant = Instant.parse(node.textValue());
            return instant.isBefore(Instant.EPOCH) || instant.isAfter(LATEST_SAMPLE) ? null : instant;
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
