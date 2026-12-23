package com.mt.wms.deviceinbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.util.Optional;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DeviceInbox {
    private static final Logger log = LoggerFactory.getLogger(DeviceInbox.class);
    private static final int MAX_BODY = 1024 * 1024;
    private static final long MAX_TIMESTAMP = 253402300799999L;
    private static final String SCAN = "S2-PT-EXT-06-020";
    private static final String TAG = "S2-PT-EXT-06-011";
    private final ObjectMapper json;
    private final JdbcClient jdbc;

    public DeviceInbox(ObjectMapper json, JdbcClient jdbc) {
        this.json = json;
        this.jdbc = jdbc;
    }

    void verifyStorage() {
        jdbc.sql("SELECT event_id FROM public.wms_device_inbox LIMIT 1").query(String.class).optional();
        jdbc.sql("SELECT event_id FROM public.wms_device_inbox_conflict LIMIT 1").query(String.class).optional();
    }

    // MQTT carries the id in the envelope and the nested device event, not a separate key.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void storeMqtt(byte[] body) throws IOException {
        persist(null, body);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void store(String key, byte[] body) throws IOException {
        if (key == null) throw invalid();
        persist(key, body);
    }

    private void persist(String key, byte[] body) throws IOException {
        if (body.length == 0 || body.length > MAX_BODY) throw invalid();
        var envelope = json.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(body);
        if (envelope == null || !envelope.isObject()) throw invalid();
        var event = envelope.path("event");
        var id = envelope.path("event_id").asText();
        var device = event.path("device_id").asText();
        var wire = envelope.path("wire_sha256").asText();
        if (!"b.device-committed.v1".equals(envelope.path("schema_version").asText())
                || !"b.device-event.v1".equals(event.path("schema_version").asText())
                || !isTrue(envelope.path("simulated")) || !isTrue(event.path("simulated"))
                || (key != null && !id.equals(key)) || !id.equals(event.path("event_id").asText())
                || !id.matches("[A-Za-z0-9_.-]{1,63}:[A-Za-z0-9_.-]{1,63}:SIM-[A-Za-z0-9_.-]{1,59}:[1-9][0-9]{0,18}")
                || !device.equals(id.split(":")[2]) || !wire.matches("[a-f0-9]{64}")
                || !event.path("replayed").isBoolean()) throw invalid();
        long observed = timestamp(event.path("observed_ts_ms"));
        timestamp(envelope.path("committed_ms"));
        var source = event.path("source_ts_ms");
        Long sourceMs = source.isNull() ? null : timestamp(source);
        var scan = classify(event, id, device, observed);
        String digest = hash(body);
        String raw = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
        try {
            jdbc.sql("""
                    INSERT INTO public.wms_device_inbox
                      (event_id, device_id, wire_sha256, payload_sha256, payload, observed_ms, source_ms, label, review_reason)
                    VALUES (:id,:device,:wire,:digest,:payload,:observed,:source,:label,:reason)
                    """).param("id", id).param("device", device).param("wire", wire).param("digest", digest)
                    .param("payload", raw).param("observed", observed)
                    .param("source", sourceMs).param("label", scan.label()).param("reason", scan.reason()).update();
        } catch (DuplicateKeyException duplicate) {
            String previous = jdbc.sql("SELECT payload_sha256 FROM public.wms_device_inbox WHERE event_id=:id")
                    .param("id", id).query(String.class).single();
            if (!digest.equals(previous)) recordConflict(id, digest, wire, raw);
        }
    }

    private void recordConflict(String id, String digest, String wire, String raw) {
        try {
            jdbc.sql("""
                    INSERT INTO public.wms_device_inbox_conflict (event_id, payload_sha256, wire_sha256, payload)
                    VALUES (:id,:digest,:wire,:payload)
                    """).param("id", id).param("digest", digest).param("wire", wire)
                    .param("payload", raw).update();
        } catch (DuplicateKeyException duplicate) {
            // This event and payload were already quarantined.
            return;
        }
        log.warn("设备事件内容冲突已留档，事件编号={}", id);
    }

    public Event event(String eventId, String deviceId) {
        return jdbc.sql("""
                SELECT event_id, label, review_reason, observed_ms, source_ms FROM public.wms_device_inbox
                WHERE event_id=:id AND device_id=:device
                """).param("id", eventId).param("device", deviceId)
                .query(Event.class).optional().orElseThrow(() -> new IllegalArgumentException("当前范围没有该设备事件"));
    }

    public boolean conflicted(String eventId) {
        return jdbc.sql("SELECT EXISTS(SELECT 1 FROM public.wms_device_inbox_conflict WHERE event_id=:id)")
                .param("id", eventId).query(Boolean.class).single();
    }

    public Optional<ScaleReading> scale(String eventId, String deviceId) {
        return jdbc.sql("""
                SELECT payload, observed_ms FROM public.wms_device_inbox
                WHERE event_id=:id AND device_id=:device
                """).param("id", eventId).param("device", deviceId)
                .query((row,index)->new StoredScale(row.getString("payload"),row.getLong("observed_ms")))
                .optional().map(row->readScale(eventId,row.payload(),row.observedMs()));
    }

    private ScaleReading readScale(String id, String payload, long observed) {
        try {
            JsonNode event = json.readTree(payload).path("event");
            if (event.path("replayed").asBoolean() || conflicted(id))
                throw new IllegalArgumentException("称重事件存在重放或内容冲突");
            return parseScale(id, event.path("payload").path("points"), observed);
        } catch (IOException error) {
            throw new IllegalArgumentException("模拟地磅数据格式无效",error);
        }
    }

    public static ScaleReading parseScale(String id, JsonNode points, long observed) {
        try {
            if (!isTrue(weightPoint(points,"S2-PT-IMG-05-005").path("value")))
                throw new IllegalArgumentException("地磅读数未稳定，请重新采样");
            int gross = kilograms(weightPoint(points,"S2-PT-IMG-05-008"));
            int tare = kilograms(weightPoint(points,"S2-PT-IMG-05-009"));
            int net = kilograms(weightPoint(points,"S2-PT-IMG-05-007"));
            if (tare <= 0 || gross <= tare || gross - tare != net)
                throw new IllegalArgumentException("地磅毛重、皮重和净重不一致");
            return new ScaleReading(id,gross,tare,BigDecimal.valueOf(net,3),observed);
        } catch (ArithmeticException error) {
            throw new IllegalArgumentException("模拟地磅数据格式无效",error);
        }
    }

    private static JsonNode weightPoint(JsonNode points, String code) {
        JsonNode match = null;
        for (JsonNode point : points) {
            if (!code.equals(point.path("point_code").asText())) continue;
            if (match != null || !good(point) || point.path("value").isNull() || point.path("value").isMissingNode())
                throw new IllegalArgumentException("称重测点重复、缺失或质量不合格");
            match = point;
        }
        if (match == null) throw new IllegalArgumentException("缺少所需的称重测点");
        return match;
    }

    private static int kilograms(JsonNode point) {
        JsonNode value = point.path("value");
        if (!value.isNumber()) throw new IllegalArgumentException("称重测点须为数值");
        return switch (point.path("unit").asText()) {
            case "kg", "千克" -> value.decimalValue().intValueExact();
            case "t", "吨" -> value.decimalValue().movePointRight(3).intValueExact();
            default -> throw new IllegalArgumentException("不支持的称重单位");
        };
    }

    private record StoredScale(String payload,long observedMs) {}

    public record ScaleReading(String eventId, int grossKg, int tareKg, BigDecimal netTonnes, long observedMs) {}

    public static final String LAB_LEVEL = "LAB-SILO-LEVEL-M";

    public static BigDecimal parseLabLevel(JsonNode points) {
        var pt = points.path(0);
        var value = pt.path("value");
        if (!points.isArray() || points.size()!=1 || !LAB_LEVEL.equals(pt.path("point_code").asText())
                || !good(pt) || !"m".equals(pt.path("unit").asText()) || !value.isNumber()
                || value.asDouble()<0 || value.asDouble()>30 || !Double.isFinite(value.asDouble())
                || value.decimalValue().scale()>2)
            throw new IllegalArgumentException("料位质量异常或超出量程");
        return value.decimalValue();
    }

    // A non-scanner can be a valid observation without being a receivable barcode.
    private static Scan classify(JsonNode event, String id, String device, long observed) {
        if (event.path("replayed").booleanValue()) return new Scan(null, "主动重放事件仅供核对");
        JsonNode points = event.path("payload").path("points");
        if (id.startsWith("LAB3:")) {
            try {
                if ("SIM-LAB-SCALE".equals(device)) {
                    parseScale(id,points,observed);
                    return new Scan(null,null);
                }
                if ("SIM-LAB-SILO".equals(device)) {
                    parseLabLevel(points);
                    return new Scan(null,null);
                }
            } catch (IllegalArgumentException invalidReading) {
                return new Scan(null,invalidReading.getMessage());
            }
        }
        if (!points.isArray()) return new Scan(null, "消息没有扫码测点");
        JsonNode scan = null, tag = null;
        for (JsonNode point : points) {
            String code = point.path("point_code").asText();
            if (SCAN.equals(code)) {
                if (scan != null) return new Scan(null, "扫码测点重复");
                scan = point;
            }
            if (TAG.equals(code)) {
                if (tag != null) return new Scan(null, "标签测点重复");
                tag = point;
            }
        }
        if (scan == null || !good(scan) || !scan.path("value").isTextual()
                || !scan.path("value").textValue().matches("[!-~](?:[ -~]{0,94}[!-~])?"))
            return new Scan(null, "扫码值缺失、格式无效或质量非 GOOD");
        if (tag != null && (!good(tag) || !tag.path("value").equals(scan.path("value"))))
            return new Scan(null, "标签值与扫码值不一致或质量非 GOOD");
        return new Scan(scan.path("value").textValue(), null);
    }

    private static boolean good(JsonNode point) { return "GOOD".equals(point.path("quality_code").asText()); }
    private static boolean isTrue(JsonNode value) { return value.isBoolean() && value.booleanValue(); }
    private static long timestamp(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0
                || value.longValue() > MAX_TIMESTAMP) throw invalid();
        return value.longValue();
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("不是有效的公共底座模拟已提交事件"); }

    public static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private record Scan(String label, String reason) {}
    public record Event(String eventId, String label, String reviewReason, long observedMs, Long sourceMs) {}
}
