package com.bproject.safety.module.publicdata.mq;

import com.bproject.safety.infrastructure.mqtt.CorefluxMqttGateway;
import com.bproject.safety.module.publicdata.service.PublicInboxProcessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 公共底座已提交事件 Coreflux MQTT 消费器（替代原 RocketMQ 消费器）。
 *
 * <p>仅当 {@code app.public-data.enabled=true}、{@code app.coreflux.enabled=true}
 * 且配置了 {@code app.coreflux.public-data-topic} 时注册订阅。
 * 延续两段式幂等收件箱语义：先 {@code ensureInbox} 落箱，再 {@code processMapped} 映射，
 * 失败留痕 {@code FAILED} 供后续补偿重跑。</p>
 */
@Component
@ConditionalOnProperty(prefix = "app.public-data", name = "enabled", havingValue = "true")
public class PublicDataMqttConsumer {

    private static final Logger log = LoggerFactory.getLogger(PublicDataMqttConsumer.class);

    private final CorefluxMqttGateway mqttGateway;
    private final PublicInboxProcessor processor;
    private final ObjectMapper objectMapper;

    public PublicDataMqttConsumer(CorefluxMqttGateway mqttGateway,
                                  PublicInboxProcessor processor,
                                  ObjectMapper objectMapper) {
        this.mqttGateway = mqttGateway;
        this.processor = processor;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    void start() {
        if (!mqttGateway.isEnabled()) {
            return;
        }
        String topic = mqttGateway.properties().publicDataTopic();
        if (topic == null || topic.isBlank()) {
            return;
        }
        mqttGateway.subscribe(topic, mqttGateway.properties().qos(), (t, payload) -> handle(payload));
        log.info("公共底座事件 Coreflux MQTT 订阅已注册 topic={} qos={}", topic, mqttGateway.properties().qos());
    }

    public void handle(byte[] bytes) throws Exception {
        if (bytes == null || bytes.length == 0) {
            return;
        }
        JsonNode envelope = objectMapper.readTree(bytes);
        if (!"b.device-committed.v1".equals(envelope.path("schema_version").asText())
                || !envelope.path("simulated").asBoolean()) {
            log.warn("非公共已提交信封，忽略 schema={}", envelope.path("schema_version").asText());
            return;
        }
        String eventId = envelope.path("event_id").asText();
        if (eventId.isBlank()) {
            log.warn("公共事件缺少 event_id，忽略");
            return;
        }
        processor.ensureInbox(eventId,
                envelope.path("committed_ms").asLong(0),
                envelope.path("wire_sha256").asText(null),
                envelope.path("event"));
        try {
            processor.processMapped(eventId, envelope);
        } catch (Exception e) {
            processor.markFailed(eventId, e.getMessage());
            throw e;
        }
    }
}
