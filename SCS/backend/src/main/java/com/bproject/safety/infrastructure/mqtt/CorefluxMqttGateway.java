package com.bproject.safety.infrastructure.mqtt;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.paho.client.mqttv3.IMqttClient;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Coreflux MQTT 基础设施网关（单进程单连接、每副本唯一 clientId、断线后台重连与自动重订阅）。
 *
 * <p>设计边界：
 * <ul>
 *   <li>{@code app.coreflux.enabled=false} 时零网络连接、零后台线程，本地开发与单测零依赖；</li>
 *   <li>启用后启动阶段非阻塞连接：Broker 短暂不可达不会阻断应用启动，后台定时重连并自动恢复全部订阅；</li>
 *   <li>支持匿名无密码连接（Coreflux 默认口径），也兼容配置可选账号密码与 {@code ssl://}。</li>
 * </ul>
 */
@Component
@EnableConfigurationProperties(CorefluxProperties.class)
public class CorefluxMqttGateway implements MqttCallback {

    private static final Logger log = LoggerFactory.getLogger(CorefluxMqttGateway.class);

    @FunctionalInterface
    public interface MessageHandler {
        void onMessage(String topic, byte[] payload) throws Exception;
    }

    @FunctionalInterface
    interface ClientFactory {
        IMqttClient create(String brokerUrl, String clientId) throws MqttException;
    }

    private record Subscription(String topicFilter, int qos, MessageHandler handler) {}

    private final CorefluxProperties properties;
    private final ClientFactory clientFactory;
    private final String resolvedClientId;
    private final CopyOnWriteArrayList<Subscription> subscriptions = new CopyOnWriteArrayList<>();
    private final AtomicLong publishedCount = new AtomicLong();
    private final AtomicLong receivedCount = new AtomicLong();
    private final Object lifecycleLock = new Object();

    private ScheduledExecutorService reconnectExecutor;
    private volatile IMqttClient client;
    private volatile boolean stopping;
    private volatile Instant lastConnectedAt;
    private volatile String lastError;
    private int consecutiveFailures;

    @Autowired
    public CorefluxMqttGateway(CorefluxProperties properties) {
        this(properties, (url, id) -> new MqttClient(url, id, new MemoryPersistence()), null);
    }

    CorefluxMqttGateway(CorefluxProperties properties, ClientFactory clientFactory, String hostnameOverride) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.clientFactory = Objects.requireNonNull(clientFactory, "clientFactory");
        this.resolvedClientId = CorefluxProperties.resolveClientId(properties.clientId(), hostnameOverride);
        if (properties.enabled()) {
            CorefluxProperties.validateBrokerUrl(properties.brokerUrl());
        }
    }

    @PostConstruct
    public void start() {
        if (!properties.enabled()) {
            log.debug("Coreflux MQTT 已禁用 (app.coreflux.enabled=false)");
            return;
        }
        reconnectExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "scs-coreflux-mqtt");
            t.setDaemon(true);
            return t;
        });
        reconnectExecutor.scheduleWithFixedDelay(
                this::ensureConnected,
                0,
                properties.reconnectIntervalSeconds(),
                TimeUnit.SECONDS);
        log.info("Coreflux MQTT 网关已启动 broker={} clientId={}", properties.brokerUrl(), resolvedClientId);
    }

    public boolean isEnabled() {
        return properties.enabled();
    }

    public CorefluxProperties properties() {
        return properties;
    }

    public String brokerUrl() {
        return properties.brokerUrl();
    }

    public String clientId() {
        return resolvedClientId;
    }

    public boolean isConnected() {
        IMqttClient current = client;
        return properties.enabled() && !stopping && current != null && current.isConnected();
    }

    public String lastErrorOrDefault(String fallback) {
        String err = lastError;
        return (err == null || err.isBlank()) ? fallback : err;
    }

    /** 注册主题订阅（连接前注册会在建连后自动订阅；已连接时立即向 Broker 发起订阅）。 */
    public void subscribe(String topicFilter, int qos, MessageHandler handler) {
        if (topicFilter == null || topicFilter.isBlank() || handler == null) {
            return;
        }
        int safeQos = Math.max(0, Math.min(2, qos));
        Subscription sub = new Subscription(topicFilter.trim(), safeQos, handler);
        subscriptions.add(sub);
        synchronized (lifecycleLock) {
            IMqttClient current = client;
            if (current != null && current.isConnected()) {
                try {
                    current.subscribe(sub.topicFilter(), sub.qos());
                    log.info("Coreflux MQTT 订阅成功 topic={} qos={}", sub.topicFilter(), sub.qos());
                } catch (MqttException ex) {
                    lastError = "subscribe failed: " + ex.getMessage();
                    log.warn("Coreflux MQTT 即时订阅失败（重连时将自动恢复）topic={}: {}", sub.topicFilter(), ex.getMessage());
                }
            }
        }
    }

    public boolean publish(String topic, String payload) {
        if (payload == null) {
            return false;
        }
        return publish(topic, payload.getBytes(StandardCharsets.UTF_8), properties.qos(), false);
    }

    public boolean publish(String topic, byte[] payload, int qos, boolean retained) {
        if (!properties.enabled() || stopping || topic == null || topic.isBlank() || payload == null) {
            return false;
        }
        IMqttClient current = client;
        if (current == null || !current.isConnected()) {
            return false;
        }
        try {
            MqttMessage msg = new MqttMessage(payload);
            msg.setQos(Math.max(0, Math.min(2, qos)));
            msg.setRetained(retained);
            current.publish(topic, msg);
            publishedCount.incrementAndGet();
            return true;
        } catch (MqttException ex) {
            lastError = "publish failed: " + ex.getMessage();
            log.warn("Coreflux MQTT 发布失败 topic={}: {}", topic, ex.getMessage());
            return false;
        }
    }

    /** 后台周期检查连接状态；断线后重建连接并恢复全部订阅。 */
    void ensureConnected() {
        if (!properties.enabled() || stopping) {
            return;
        }
        synchronized (lifecycleLock) {
            if (stopping) {
                return;
            }
            try {
                if (client == null) {
                    IMqttClient created = clientFactory.create(properties.brokerUrl(), resolvedClientId);
                    created.setCallback(this);
                    if (created instanceof MqttClient concrete) {
                        concrete.setTimeToWait(Math.max(5_000L, properties.connectionTimeoutSeconds() * 2000L));
                    }
                    client = created;
                }
                if (!client.isConnected()) {
                    client.connect(buildConnectOptions());
                    lastConnectedAt = Instant.now();
                    lastError = null;
                    consecutiveFailures = 0;
                    resubscribeAllLocked();
                    log.info("Coreflux MQTT 已连接 broker={} clientId={} topics={}",
                            properties.brokerUrl(), resolvedClientId, subscribedTopicFilters());
                }
            } catch (Exception ex) {
                lastError = ex.getClass().getSimpleName() + ": " + ex.getMessage();
                if (++consecutiveFailures % 12 == 1) {
                    log.warn("Coreflux MQTT 连接暂不可用，后台重试 broker={} clientId={} err={}",
                            properties.brokerUrl(), resolvedClientId, lastError);
                }
            }
        }
    }

    private void resubscribeAllLocked() throws MqttException {
        IMqttClient current = client;
        if (current == null || !current.isConnected()) {
            return;
        }
        for (String filter : subscribedTopicFilters()) {
            int maxQos = subscriptions.stream()
                    .filter(s -> s.topicFilter().equals(filter))
                    .mapToInt(Subscription::qos)
                    .max()
                    .orElse(properties.qos());
            current.subscribe(filter, maxQos);
        }
    }

    MqttConnectOptions buildConnectOptions() {
        MqttConnectOptions opts = new MqttConnectOptions();
        opts.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
        opts.setCleanSession(true);
        opts.setAutomaticReconnect(false);
        opts.setConnectionTimeout(properties.connectionTimeoutSeconds());
        opts.setKeepAliveInterval(properties.keepAliveSeconds());
        if (!properties.username().isBlank()) {
            opts.setUserName(properties.username());
            if (!properties.password().isEmpty()) {
                opts.setPassword(properties.password().toCharArray());
            }
        }
        return opts;
    }

    public List<String> subscribedTopicFilters() {
        return subscriptions.stream().map(Subscription::topicFilter).distinct().toList();
    }

    public Map<String, Object> statusSnapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", properties.enabled());
        out.put("connected", isConnected());
        out.put("brokerUrl", properties.brokerUrl());
        out.put("clientId", resolvedClientId);
        out.put("subscribedTopics", subscribedTopicFilters());
        out.put("publishedCount", publishedCount.get());
        out.put("receivedCount", receivedCount.get());
        if (lastConnectedAt != null) {
            out.put("lastConnectedAt", lastConnectedAt.toString());
        }
        if (lastError != null && !lastError.isBlank()) {
            out.put("lastError", lastError);
        }
        return out;
    }

    @Override
    public void connectionLost(Throwable cause) {
        if (stopping) {
            return;
        }
        lastError = cause == null ? "connection lost" : cause.getClass().getSimpleName() + ": " + cause.getMessage();
        log.warn("Coreflux MQTT 连接断开，等待后台重连 clientId={} reason={}", resolvedClientId, lastError);
    }

    @Override
    public void messageArrived(String topic, MqttMessage message) {
        receivedCount.incrementAndGet();
        byte[] payload = message == null || message.getPayload() == null ? new byte[0] : message.getPayload();
        for (Subscription sub : subscriptions) {
            if (!topicMatches(sub.topicFilter(), topic)) {
                continue;
            }
            try {
                sub.handler().onMessage(topic, payload);
            } catch (Exception ex) {
                log.warn("Coreflux MQTT 消息处理失败 topic={}: {}", topic, ex.getMessage());
            }
        }
    }

    @Override
    public void deliveryComplete(IMqttDeliveryToken token) {
        // 轻量异步发送回调，无需额外动作
    }

    @PreDestroy
    public void stop() {
        stopping = true;
        if (reconnectExecutor != null) {
            reconnectExecutor.shutdownNow();
        }
        synchronized (lifecycleLock) {
            IMqttClient current = client;
            client = null;
            if (current != null) {
                try {
                    if (current.isConnected()) {
                        current.disconnectForcibly(1000, 1000);
                    }
                } catch (Exception ignored) {
                }
                try {
                    current.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** MQTT 3.1.1 主题通配符匹配（精确匹配 + 单级 '+' + 多级 '#'）。 */
    static boolean topicMatches(String filter, String topic) {
        if (filter == null || topic == null) {
            return false;
        }
        if (filter.equals(topic) || "#".equals(filter)) {
            return true;
        }
        String[] fLevels = filter.split("/", -1);
        String[] tLevels = topic.split("/", -1);
        for (int i = 0; i < fLevels.length; i++) {
            String f = fLevels[i];
            if ("#".equals(f)) {
                return true;
            }
            if (i >= tLevels.length) {
                return false;
            }
            if (!"+".equals(f) && !f.equals(tLevels[i])) {
                return false;
            }
        }
        return fLevels.length == tLevels.length;
    }
}
