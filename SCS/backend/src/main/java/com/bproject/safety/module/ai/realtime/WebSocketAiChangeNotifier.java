package com.bproject.safety.module.ai.realtime;

import com.bproject.safety.common.realtime.LiveEvent;
import com.bproject.safety.common.realtime.LiveEventGate;
import com.bproject.safety.common.realtime.LiveEventTypes;
import com.bproject.safety.common.realtime.WebSocketSessionRegistry;
import com.bproject.safety.infrastructure.mqtt.CorefluxMqttGateway;
import com.bproject.safety.module.ai.model.DemoAiEvent;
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
 * AI 事件变更 → LiveEvent 广播：AiEventService → 本发布器 → WebSocketSessionRegistry。
 * data 只含 aiEventId/status/confidence/type/linkedAlertId 轻量摘要，禁止携带检测框数组与截图。
 */
@Component
public class WebSocketAiChangeNotifier implements AiChangeNotifier {

    private static final Logger log = LoggerFactory.getLogger(WebSocketAiChangeNotifier.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final WebSocketSessionRegistry registry;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final LiveEventGate gate;
    @Nullable
    private final CorefluxMqttGateway mqttGateway;

    public WebSocketAiChangeNotifier(WebSocketSessionRegistry registry, ObjectMapper objectMapper, Clock clock,
                                     LiveEventGate gate) {
        this(registry, objectMapper, clock, gate, null);
    }

    @Autowired
    public WebSocketAiChangeNotifier(WebSocketSessionRegistry registry, ObjectMapper objectMapper, Clock clock,
                                     LiveEventGate gate, @Nullable CorefluxMqttGateway mqttGateway) {
        this.registry = registry;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.gate = gate;
        this.mqttGateway = mqttGateway;
    }

    @Override
    public void changed(String op, DemoAiEvent after) {
        if (after == null) {
            return;
        }
        // Phase B：跨聚合 workflow 缓冲期间延迟到所有 save（含 AI 事件回写）成功后发送。
        gate.emit(() -> {
            try {
                String type = switch (op) {
                    case "new" -> LiveEventTypes.AI_NEW;
                    case "reviewed" -> LiveEventTypes.AI_REVIEWED;
                    default -> LiveEventTypes.AI_CHANGED;
                };
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("aiEventId", after.id);
                data.put("status", after.getStatus());
                data.put("statusCode", after.statusCode);
                data.put("confidence", after.confidence);
                data.put("type", after.type);
                data.put("changeType", op);
                data.put("area", after.area);
                data.put("camera", after.camera);
                if (after.linkedAlertId != null) {
                    data.put("linkedAlertId", after.linkedAlertId);
                }
                LiveEvent event = LiveEvent.of(type, OffsetDateTime.now(clock.withZone(ZONE)).toString(), null, data);
                String json = objectMapper.writeValueAsString(event);
                registry.broadcast(new TextMessage(json));
                relayToCoreflux(event.eventId(), json);
            } catch (RuntimeException ex) {
                log.warn("publish ai live event failed op={} id={}: {}", op, after.id, ex.getMessage());
            } catch (Exception ex) {
                log.warn("serialize ai live event failed op={} id={}: {}", op, after.id, ex.getMessage());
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
            log.debug("relay ai live event to Coreflux MQTT failed: {}", ex.getMessage());
        }
    }
}
