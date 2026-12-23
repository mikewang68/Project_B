package com.mt.wms.deviceinbox;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "wms.device-inbox.mqtt.enabled", havingValue = "true")
public class DeviceInboxConsumer implements MqttCallback {
    private static final Logger log = LoggerFactory.getLogger(DeviceInboxConsumer.class);
    private final DeviceInbox inbox;
    private final MqttClient client;
    private final MqttConnectOptions options = new MqttConnectOptions();
    private final String topic;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "wms-device-mqtt");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean subscribed;
    private volatile boolean stopping;
    private int failures;

    DeviceInboxConsumer(DeviceInbox inbox,
            @Value("${wms.device-inbox.mqtt.uri}") String uri,
            @Value("${wms.device-inbox.mqtt.client-id}") String clientId,
            @Value("${wms.device-inbox.mqtt.topic}") String topic,
            @Value("${wms.device-inbox.mqtt.username}") String username,
            @Value("${wms.device-inbox.mqtt.password}") String password) throws MqttException {
        validate(uri, clientId, topic, username, password);
        this.inbox = inbox;
        this.topic = topic;
        this.client = new MqttClient(uri, clientId, new MemoryPersistence());
        client.setCallback(this);
        client.setTimeToWait(12000);
        options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
        options.setCleanSession(false);
        options.setConnectionTimeout(6);
        options.setKeepAliveInterval(20);
        options.setHttpsHostnameVerificationEnabled(true);
        options.setUserName(username);
        options.setPassword(password.toCharArray());
    }

    static void validate(String address, String id, String topic, String user, String password) {
        URI uri;
        try {
            uri = URI.create(address);
        } catch (IllegalArgumentException malformed) {
            throw new IllegalArgumentException("MQTT 地址格式无效");
        }
        boolean local = uri.getHost() != null && Set.of("127.0.0.1", "[::1]", "localhost").contains(uri.getHost());
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                || uri.getFragment() != null || !uri.getPath().isEmpty()
                || uri.getPort() < 1 || uri.getPort() > 65535
                || !("ssl".equals(uri.getScheme()) || (local && "tcp".equals(uri.getScheme()))))
            throw new IllegalArgumentException("MQTT 需使用 ssl://主机:端口，仅本机回环允许 tcp");
        if (!id.matches("[A-Za-z0-9_.-]{1,100}") || user.isBlank() || password.isBlank()
                || topic.isBlank() || topic.contains("+") || topic.contains("#") || topic.startsWith("$")
                || topic.indexOf(0) >= 0 || topic.length() > 512)
            throw new IllegalArgumentException("请配置唯一 MQTT 客户端 ID、账号、密码和单一设备主题");
    }

    @PostConstruct
    void start() {
        inbox.verifyStorage();
        worker.scheduleWithFixedDelay(this::ensureSubscribed, 0, 5, TimeUnit.SECONDS);
    }

    public boolean ready() {
        return !stopping && subscribed && client.isConnected();
    }

    /** Local panel simulator only. Do not acknowledge a delivery on behalf of the subscriber. */
    public void publishLabEvent(byte[] payload) {
        if (!ready() || !"tcp://127.0.0.1:1883".equals(client.getServerURI())
                || !"wms/lab/device/committed/v1".equals(topic))
            throw new IllegalArgumentException("本机 MQTT 未连接或主题不符，请检查连接状态");
        try {
            client.publish(topic, payload, 1, false);
        } catch (MqttException failure) {
            throw new IllegalArgumentException("消息发送未确认，请先核对接收记录");
        }
    }

    private void ensureSubscribed() {
        if (stopping || ready()) return;
        try {
            subscribed = false;
            if (!client.isConnected()) client.connect(options);
            // A broker restart can lose the old subscription even with a persistent session.
            int granted = client.subscribeWithResponse(topic, 1).getGrantedQos()[0];
            if (granted != 1) throw new IllegalStateException("订阅未获 QoS 1");
            subscribed = true;
            failures = 0;
            log.info("MQTT 设备事件订阅成功，QoS 1");
        } catch (Exception failure) {
            if (!stopping && ++failures % 12 == 1)
                log.warn("MQTT 未就绪，后台重试，类型={}", failure.getClass().getSimpleName());
        }
    }

    @Override
    public void connectionLost(Throwable cause) {
        subscribed = false;
        if (!stopping) log.warn("MQTT 已断开，等待重连");
    }

    @Override
    public void messageArrived(String incoming, MqttMessage message) throws Exception {
        if (!topic.equals(incoming) || message.isRetained()) {
            log.warn("已忽略非目标主题或保留的设备消息");
            return;
        }
        byte[] body = message.getPayload();
        try {
            // Paho sends PUBACK only after this synchronous callback succeeds.
            inbox.storeMqtt(body);
        } catch (IOException | IllegalArgumentException malformed) {
            log.warn("设备消息格式无效，已拒收，sha256={}", DeviceInbox.hash(body));
        } catch (RuntimeException failure) {
            log.error("设备事件写入失败，本次不确认，类型={}", failure.getClass().getSimpleName());
            throw failure;
        }
    }

    @Override
    public void deliveryComplete(IMqttDeliveryToken token) { /* subscriber only */ }

    @PreDestroy
    void stop() {
        stopping = true;
        worker.shutdownNow();
        try {
            if (client.isConnected()) client.disconnect(3000);
        } catch (MqttException failure) {
            log.warn("MQTT 断开失败，原因码={}", failure.getReasonCode());
        } finally {
            try { client.close(true); }
            catch (MqttException failure) { log.warn("MQTT 关闭失败，原因码={}", failure.getReasonCode()); }
        }
    }
}
