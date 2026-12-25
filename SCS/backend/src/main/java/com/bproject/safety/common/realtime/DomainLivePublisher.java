package com.bproject.safety.common.realtime;

import com.bproject.safety.infrastructure.mqtt.CorefluxMqttGateway;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;

/**
 * 领域实时事件通用发布器：人员 / 围栏 / 防碰撞等感知模块共用，避免每个模块各写一套 WS 广播。
 *
 * <p>data 只放 id / 状态 / 风险等轻量摘要，禁止携带完整详情；客户端收到后按 REST 重新拉取。
 * 广播为 best-effort：序列化或发送失败只记录日志，不影响业务写操作结果。
 * 启用 Coreflux MQTT 时自动将事件同步至对端副本（通过 {@code originClientId} 防回环重复广播）。</p>
 */
@Component
public class DomainLivePublisher {

    private static final Logger log = LoggerFactory.getLogger(DomainLivePublisher.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final int MAX_RECENT_EVENT_IDS = 2048;

    private final WebSocketSessionRegistry registry;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final LiveEventGate gate;
    @Nullable
    private final CorefluxMqttGateway mqttGateway;
    private final java.util.Set<String> seenRemoteEventKeys = java.util.Collections.synchronizedSet(
            java.util.Collections.newSetFromMap(new java.util.LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_RECENT_EVENT_IDS;
                }
            }));

    public DomainLivePublisher(WebSocketSessionRegistry registry, ObjectMapper objectMapper, Clock clock,
                               LiveEventGate gate) {
        this(registry, objectMapper, clock, gate, null);
    }

    @Autowired
    public DomainLivePublisher(WebSocketSessionRegistry registry, ObjectMapper objectMapper, Clock clock,
                               LiveEventGate gate, @Nullable CorefluxMqttGateway mqttGateway) {
        this.registry = registry;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.gate = gate;
        this.mqttGateway = mqttGateway;
    }

    @PostConstruct
    void subscribeCrossReplicaBroadcast() {
        if (mqttGateway == null || !mqttGateway.isEnabled() || !mqttGateway.properties().liveBroadcastEnabled()) {
            return;
        }
        String topic = mqttGateway.properties().liveBroadcastTopic();
        mqttGateway.subscribe(topic, 0, this::onRemoteLiveEvent);
    }

    public void publish(String type, Map<String, Object> data) {
        // Phase B：跨聚合 workflow 缓冲期间只入队，所有 save 成功后由 LiveEventGate.flush 统一发送。
        gate.emit(() -> {
            try {
                String ts = OffsetDateTime.now(clock.withZone(ZONE)).toString();
                LiveEvent event = LiveEvent.of(type, ts, null, data);
                String json = objectMapper.writeValueAsString(event);
                registry.broadcast(new TextMessage(json));
                relayToCoreflux(event.eventId(), json);
            } catch (Exception ex) {
                log.warn("publish domain live event failed type={}: {}", type, ex.getMessage());
            }
        });
    }

    public void relayToCoreflux(@Nullable String eventId, String liveEventJson) {
        if (mqttGateway == null || !mqttGateway.isEnabled() || !mqttGateway.properties().liveBroadcastEnabled()) {
            return;
        }
        try {
            Map<String, Object> env = new java.util.LinkedHashMap<>();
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
            log.debug("relay domain live event to Coreflux MQTT failed: {}", ex.getMessage());
        }
    }

    void onRemoteLiveEvent(String topic, byte[] rawPayload) {
        if (mqttGateway == null || rawPayload == null || rawPayload.length == 0) {
            return;
        }
        try {
            JsonNode node = objectMapper.readTree(rawPayload);
            String origin = node.path("originClientId").asText("");
            if (origin.isBlank() || origin.equals(mqttGateway.clientId())) {
                return;
            }
            String payload = node.path("payload").asText("");
            if (payload.isBlank()) {
                return;
            }
            String eventId = node.path("eventId").asText("");
            if (eventId.isBlank()) {
                try {
                    eventId = objectMapper.readTree(payload).path("eventId").asText("");
                } catch (Exception ignored) {
                }
            }
            if (!eventId.isBlank() && !seenRemoteEventKeys.add(origin + ":" + eventId)) {
                return;
            }
            registry.broadcast(new TextMessage(payload));
        } catch (Exception ex) {
            log.debug("ignore malformed Coreflux live broadcast on {}: {}", topic, ex.getMessage());
        }
    }
}
