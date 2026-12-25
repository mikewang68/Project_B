package com.bproject.safety.module.alert.realtime;

import com.bproject.safety.common.realtime.LiveEvent;
import com.bproject.safety.common.realtime.LiveEventGate;
import com.bproject.safety.common.realtime.LiveEventTypes;
import com.bproject.safety.common.realtime.WebSocketSessionRegistry;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.infrastructure.mqtt.CorefluxMqttGateway;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.service.AlertChangeNotifier;
import com.bproject.safety.module.platform.AlertLevelCompat;
import com.bproject.safety.module.platform.SysEffectiveConfigClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;

/**
 * 告警变更 → LiveEvent 广播：AlertService → 本发布器 → WebSocketSessionRegistry。
 * 广播代码不散落在 Controller；未来接入 Coreflux (MQTT) 跨实例广播时只需更换本实现。
 */
@Component
public class WebSocketAlertChangeNotifier implements AlertChangeNotifier {

    private static final Logger log = LoggerFactory.getLogger(WebSocketAlertChangeNotifier.class);
    /** 性能计时日志（P03 告警推送）：记录起止毫秒时间戳，供计时样本回溯。 */
    private static final Logger perfLog = LoggerFactory.getLogger("PERF");
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final WebSocketSessionRegistry registry;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final LiveEventGate gate;
    @Nullable
    private final CorefluxMqttGateway mqttGateway;
    @Autowired(required = false)
    private SysEffectiveConfigClient sysEffectiveConfigClient;

    public WebSocketAlertChangeNotifier(WebSocketSessionRegistry registry, ObjectMapper objectMapper, Clock clock,
                                        LiveEventGate gate) {
        this(registry, objectMapper, clock, gate, null);
    }

    @Autowired
    public WebSocketAlertChangeNotifier(WebSocketSessionRegistry registry, ObjectMapper objectMapper, Clock clock,
                                        LiveEventGate gate, @Nullable CorefluxMqttGateway mqttGateway) {
        this.registry = registry;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.gate = gate;
        this.mqttGateway = mqttGateway;
    }

    @Override
    public void changed(String op, DemoAlert after) {
        if (after == null) {
            return;
        }
        // Phase B：跨聚合 workflow 缓冲期间延迟到所有 save 成功后发送。
        final String traceId = org.slf4j.MDC.get("traceId");
        final long occurredMs = after.occurredAt == null ? 0L : after.occurredAt.toInstant().toEpochMilli();
        final var ctx = ScsCentralScope.current();
        final String projectId = ctx == null ? null : ctx.projectId();
        final String regionId = ctx == null ? null : ctx.regionId();
        gate.emit(() -> {
            try {
                String type = mapType(op);
                String alarmMinLevel = sysEffectiveConfigClient != null
                        ? sysEffectiveConfigClient.alarmPushMinLevel(projectId, regionId)
                        : SysEffectiveConfigClient.DEFAULT_ALARM_PUSH_MIN_LEVEL;
                String dtsMinLevel = sysEffectiveConfigClient != null
                        ? sysEffectiveConfigClient.dtsPushMinLevel(projectId, regionId)
                        : SysEffectiveConfigClient.DEFAULT_DTS_PUSH_MIN_LEVEL;
                boolean pushEligible = AlertLevelCompat.meetsMinLevel(after.riskCode, alarmMinLevel);
                boolean dtsPopupEligible = AlertLevelCompat.meetsMinLevel(after.riskCode, dtsMinLevel);
                // 只发送轻量摘要，禁止携带完整 evidence / timeline / 详情
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("alertId", after.id);
                // 中文展示标签（兼容现有前端），同时下发机器 code
                data.put("status", after.getStatus());
                data.put("statusCode", after.statusCode);
                data.put("level", after.getRisk());
                data.put("risk", after.getRisk());
                data.put("riskCode", after.riskCode);
                data.put("changeType", op);
                data.put("title", after.title);
                data.put("area", after.area);
                data.put("assignee", after.assignee);
                data.put("pushEligible", pushEligible);
                data.put("alarmPushMinLevel", alarmMinLevel);
                data.put("dtsPopupEligible", dtsPopupEligible);
                data.put("dtsPushMinLevel", dtsMinLevel);
                if (after.mobileStage != null) {
                    data.put("mobileStage", after.mobileStage);
                }
                LiveEvent event = LiveEvent.of(type, OffsetDateTime.now(clock.withZone(ZONE)).toString(), null, data);
                String json = objectMapper.writeValueAsString(event);
                long pushStartMs = System.currentTimeMillis();
                registry.broadcast(new TextMessage(json));
                relayToCoreflux(event.eventId(), json);
                long pushEndMs = System.currentTimeMillis();
                perfLog.info("op=alert.push traceId={} alertId={} eventType={} occurredMs={} startMs={} endMs={} durationMs={} fromOccurredMs={} online={}",
                        traceId, after.id, type, occurredMs, pushStartMs, pushEndMs,
                        pushEndMs - pushStartMs, occurredMs > 0 ? pushEndMs - occurredMs : -1, registry.onlineCount());
            } catch (RuntimeException ex) {
                // 广播失败只记录，不影响业务写操作
                log.warn("publish alert live event failed op={} id={}: {}", op, after.id, ex.getMessage());
            } catch (Exception ex) {
                log.warn("serialize alert live event failed op={} id={}: {}", op, after.id, ex.getMessage());
            }
        });
    }

    private void relayToCoreflux(@Nullable String eventId, String liveEventJson) {
        if (mqttGateway == null || !mqttGateway.isEnabled() || !mqttGateway.properties().liveBroadcastEnabled()) {
            return;
        }
        try {
            Map<String, Object> env = new LinkedHashMap<>();
            env.put("originClientId", mqttGateway.clientId());
            if (eventId != null && !eventId.isBlank()) {
                env.put("eventId", eventId);
            }
            env.put("payload", liveEventJson);
            String envelope = objectMapper.writeValueAsString(env);
            mqttGateway.publish(
                    mqttGateway.properties().liveBroadcastTopic(),
                    envelope.getBytes(StandardCharsets.UTF_8),
                    0,
                    false);
        } catch (Exception ex) {
            log.debug("relay alert live event to Coreflux MQTT failed: {}", ex.getMessage());
        }
    }

    /** 后端内部操作名 → 对外 LiveEvent.type */
    private String mapType(String op) {
        return switch (op) {
            case "new" -> LiveEventTypes.ALERT_NEW;
            case "assign" -> LiveEventTypes.ALERT_ASSIGNED;
            case "treatment" -> LiveEventTypes.ALERT_TREATMENT;
            case "review" -> LiveEventTypes.ALERT_CLOSED;
            case "escalate" -> LiveEventTypes.ALERT_ESCALATED;
            case "linkage" -> LiveEventTypes.ALERT_LINKAGE_CHANGED;
            default -> LiveEventTypes.ALERT_CHANGED;
        };
    }
}
