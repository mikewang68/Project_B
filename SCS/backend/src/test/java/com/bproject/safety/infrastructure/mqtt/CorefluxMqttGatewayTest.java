package com.bproject.safety.infrastructure.mqtt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.common.realtime.LiveEventGate;
import com.bproject.safety.common.realtime.WebSocketSessionRegistry;
import com.bproject.safety.infrastructure.health.ProbeResult;
import com.bproject.safety.module.publicdata.mq.PublicDataMqttConsumer;
import com.bproject.safety.module.publicdata.repository.InMemoryPublicInboxRepository;
import com.bproject.safety.module.publicdata.service.PublicDeviceEventMapper;
import com.bproject.safety.module.publicdata.service.PublicInboxProcessorImpl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.paho.client.mqttv3.IMqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

@DisplayName("Coreflux MQTT 网关、探针、跨副本广播与公共数据消费测试")
class CorefluxMqttGatewayTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private CorefluxProperties props(boolean enabled, String publicTopic) {
        return new CorefluxProperties(
                enabled,
                "tcp://coreflux.bpoc-cloud.svc.cluster.local:1883",
                "",
                "",
                "",
                20,
                5,
                5,
                1,
                true,
                "scs/live/events",
                publicTopic);
    }

    @Test
    @DisplayName("clientId 自动生成保证每实例唯一，brokerUrl 校验仅允许有效 tcp/ssl 地址")
    void clientIdUniquenessAndBrokerUrlValidation() {
        String id1 = CorefluxProperties.resolveClientId("", "scs-758dfcc647-72grw");
        String id2 = CorefluxProperties.resolveClientId("", "scs-758dfcc647-72grw");
        assertThat(id1).startsWith("scs-scs-758dfcc647-72grw-");
        assertThat(id1).isNotEqualTo(id2);
        assertThat(id1.length()).isLessThanOrEqualTo(64);
        assertThat(id1).matches("[A-Za-z0-9_-]+");

        CorefluxProperties.validateBrokerUrl("tcp://coreflux.bpoc-cloud.svc.cluster.local:1883");
        CorefluxProperties.validateBrokerUrl("ssl://mqtt.bpoc.internal:8883");
        assertThatThrownBy(() -> CorefluxProperties.validateBrokerUrl("http://coreflux:1883"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CorefluxProperties.validateBrokerUrl("tcp://coreflux"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("禁用状态下零网络连接，探针返回 DISABLED，不阻断就绪")
    void disabledGatewayDoesNotConnectAndReportsDisabledProbe() {
        CorefluxMqttGateway.ClientFactory failingFactory = (url, id) -> {
            throw new AssertionError("禁用状态下不得创建 MQTT 客户端");
        };
        CorefluxMqttGateway gateway = new CorefluxMqttGateway(props(false, ""), failingFactory, "test-host");
        gateway.start();
        gateway.ensureConnected();

        assertThat(gateway.isEnabled()).isFalse();
        assertThat(gateway.isConnected()).isFalse();
        assertThat(gateway.publish("scs/live/events", "hello")).isFalse();

        CorefluxMqttProbe probe = new CorefluxMqttProbe(gateway);
        assertThat(probe.componentName()).isEqualTo("mqtt");
        assertThat(probe.probe().status()).isEqualTo(ProbeResult.Status.DISABLED);
        gateway.stop();
    }

    @Test
    @DisplayName("启用后匿名建连、断线自动重订阅、通配符分发及探针 UP/DOWN 联动")
    void connectResubscribeDispatchAndProbeTransitions() throws Exception {
        IMqttClient mockClient = mock(IMqttClient.class);
        AtomicBoolean connected = new AtomicBoolean(false);
        when(mockClient.isConnected()).thenAnswer(inv -> connected.get());
        ArgumentCaptor<MqttConnectOptions> optsCaptor = ArgumentCaptor.forClass(MqttConnectOptions.class);
        doAnswer(inv -> {
            connected.set(true);
            return null;
        }).when(mockClient).connect(optsCaptor.capture());

        CorefluxMqttGateway gateway = new CorefluxMqttGateway(
                props(true, "b/device-committed/v1"),
                (url, id) -> mockClient,
                "scs-pod-a");
        CorefluxMqttProbe probe = new CorefluxMqttProbe(gateway);

        assertThat(probe.probe().status()).isEqualTo(ProbeResult.Status.DOWN);

        List<String> received = new ArrayList<>();
        gateway.subscribe("scs/test/+", 1, (topic, payload) ->
                received.add(topic + "=" + new String(payload, StandardCharsets.UTF_8)));

        // 首次连接并自动订阅
        gateway.ensureConnected();
        assertThat(gateway.isConnected()).isTrue();
        assertThat(probe.probe().status()).isEqualTo(ProbeResult.Status.UP);
        assertThat(optsCaptor.getValue().getMqttVersion()).isEqualTo(MqttConnectOptions.MQTT_VERSION_3_1_1);
        assertThat(optsCaptor.getValue().getUserName()).isNull();
        assertThat(optsCaptor.getValue().getPassword()).isNull();
        verify(mockClient, times(1)).subscribe("scs/test/+", 1);

        // 发布与通配符分发
        assertThat(gateway.publish("scs/test/a", "ok")).isTrue();
        verify(mockClient, times(1)).publish(eq("scs/test/a"), any(MqttMessage.class));
        gateway.messageArrived("scs/test/a", new MqttMessage("ping".getBytes(StandardCharsets.UTF_8)));
        gateway.messageArrived("scs/other/a", new MqttMessage("ignored".getBytes(StandardCharsets.UTF_8)));
        assertThat(received).containsExactly("scs/test/a=ping");

        // 模拟断线后重连：探针转 DOWN -> 重连后恢复 UP 且自动重订阅
        connected.set(false);
        gateway.connectionLost(new RuntimeException("broker restarted"));
        assertThat(probe.probe().status()).isEqualTo(ProbeResult.Status.DOWN);

        gateway.ensureConnected();
        assertThat(probe.probe().status()).isEqualTo(ProbeResult.Status.UP);
        verify(mockClient, times(2)).subscribe("scs/test/+", 1);

        gateway.stop();
    }

    @Test
    @DisplayName("DomainLivePublisher 经 Coreflux 跨副本同步：忽略自身回环，仅转发对端副本事件")
    void domainLivePublisherCrossReplicaRelayAndEchoSuppression() throws Exception {
        IMqttClient mockClient = mock(IMqttClient.class);
        when(mockClient.isConnected()).thenReturn(true);
        AtomicReference<byte[]> lastPublished = new AtomicReference<>();
        doAnswer(inv -> {
            MqttMessage m = inv.getArgument(1);
            lastPublished.set(m.getPayload());
            return null;
        }).when(mockClient).publish(eq("scs/live/events"), any(MqttMessage.class));

        CorefluxMqttGateway gateway = new CorefluxMqttGateway(props(true, ""), (u, id) -> mockClient, "scs-pod-1");
        gateway.ensureConnected();

        WebSocketSessionRegistry registry = mock(WebSocketSessionRegistry.class);
        List<String> wsMessages = new ArrayList<>();
        doAnswer(inv -> {
            TextMessage tm = inv.getArgument(0);
            wsMessages.add(tm.getPayload());
            return null;
        }).when(registry).broadcast(any(TextMessage.class));

        DomainLivePublisher publisher = new DomainLivePublisher(
                registry, JSON, Clock.fixed(Instant.parse("2026-12-24T07:00:00Z"), ZoneOffset.UTC),
                new LiveEventGate(), gateway);
        var subscribeMethod = DomainLivePublisher.class.getDeclaredMethod("subscribeCrossReplicaBroadcast");
        subscribeMethod.setAccessible(true);
        subscribeMethod.invoke(publisher);

        publisher.publish("alert.new", Map.of("id", "ALM-1"));

        // 本副本本地广播 1 次，同时通过 Coreflux 发往对端副本
        assertThat(wsMessages).hasSize(1);
        assertThat(lastPublished.get()).isNotNull();

        // 收到自身发布的回环消息 -> 忽略，不重复推送
        gateway.messageArrived("scs/live/events", new MqttMessage(lastPublished.get()));
        assertThat(wsMessages).hasSize(1);

        // 收到对端副本（originClientId 不同）发来的事件 -> 推送到本地 WS 会话
        String peerEnvelope = JSON.writeValueAsString(Map.of(
                "originClientId", "scs-pod-2-abcdef",
                "payload", "{\"type\":\"fence.changed\",\"data\":{\"id\":\"F-01\"}}"));
        gateway.messageArrived("scs/live/events", new MqttMessage(peerEnvelope.getBytes(StandardCharsets.UTF_8)));
        assertThat(wsMessages).hasSize(2);
        assertThat(wsMessages.get(1)).contains("fence.changed");

        gateway.stop();
    }

    @Test
    @DisplayName("PublicDataMqttConsumer 幂等消费 b.device-committed.v1，非法信封忽略，映射异常留 FAILED")
    void publicDataMqttConsumerIdempotencyAndErrorHandling() throws Exception {
        InMemoryPublicInboxRepository inbox = new InMemoryPublicInboxRepository();
        PublicDeviceEventMapper mapper = mock(PublicDeviceEventMapper.class);
        when(mapper.map(any(JsonNode.class)))
                .thenReturn(new PublicDeviceEventMapper.MappingResult(1, List.of(), "ok"));
        PublicInboxProcessorImpl processor = new PublicInboxProcessorImpl(inbox, mapper);
        CorefluxMqttGateway gateway = new CorefluxMqttGateway(props(false, ""), (u, id) -> mock(IMqttClient.class), "h");
        PublicDataMqttConsumer consumer = new PublicDataMqttConsumer(gateway, processor, JSON);

        byte[] valid = ("{\"schema_version\":\"b.device-committed.v1\",\"event_id\":\"EVT-MQTT-1\","
                + "\"committed_ms\":1000,\"wire_sha256\":\"abc\",\"simulated\":true,"
                + "\"event\":{\"source_id\":\"SIM-1\",\"payload\":{\"points\":[]}}}")
                .getBytes(StandardCharsets.UTF_8);
        consumer.handle(valid);
        consumer.handle(valid); // 重复投递幂等收敛
        assertThat(inbox.statusOf("EVT-MQTT-1")).isEqualTo("PROCESSED");
        verify(mapper, times(1)).map(any(JsonNode.class));

        // 非公共信封忽略
        consumer.handle("{\"schema_version\":\"other.v1\",\"event_id\":\"EVT-IGNORE\",\"simulated\":true}"
                .getBytes(StandardCharsets.UTF_8));
        assertThat(inbox.statusOf("EVT-IGNORE")).isNull();

        // 映射抛异常时落箱保留 FAILED
        when(mapper.map(any(JsonNode.class))).thenThrow(new RuntimeException("boom"));
        byte[] failing = ("{\"schema_version\":\"b.device-committed.v1\",\"event_id\":\"EVT-MQTT-FAIL\","
                + "\"committed_ms\":1001,\"wire_sha256\":\"def\",\"simulated\":true,"
                + "\"event\":{\"source_id\":\"SIM-2\",\"payload\":{\"points\":[]}}}")
                .getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> consumer.handle(failing)).hasMessageContaining("boom");
        assertThat(inbox.statusOf("EVT-MQTT-FAIL")).isEqualTo("FAILED");
    }
}
