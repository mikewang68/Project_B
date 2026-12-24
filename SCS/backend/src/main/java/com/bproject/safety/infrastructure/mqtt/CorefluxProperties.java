package com.bproject.safety.infrastructure.mqtt;

import java.net.InetAddress;
import java.net.URI;
import java.util.UUID;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Coreflux MQTT 客户端配置（替代已清除的 RocketMQ）。
 *
 * <p>bpoc-cloud 集群约定：
 * <ul>
 *   <li>地址：{@code tcp://coreflux.bpoc-cloud.svc.cluster.local:1883}（MQTT/TCP，无 TLS）；</li>
 *   <li>认证：匿名无密码（预留可选 username/password 字段以备后续开启鉴权）；</li>
 *   <li>客户端标识：每副本唯一 {@code clientId}（未显式配置时自动按 {@code scs-<HOSTNAME>-<4位随机>} 生成）。</li>
 * </ul>
 */
@ConfigurationProperties(prefix = "app.coreflux")
public record CorefluxProperties(
        boolean enabled,
        String brokerUrl,
        String clientId,
        String username,
        String password,
        int keepAliveSeconds,
        int connectionTimeoutSeconds,
        int reconnectIntervalSeconds,
        int qos,
        boolean liveBroadcastEnabled,
        String liveBroadcastTopic,
        String publicDataTopic) {

    public static final String DEFAULT_BROKER_URL = "tcp://coreflux.bpoc-cloud.svc.cluster.local:1883";
    public static final String DEFAULT_LIVE_TOPIC = "scs/live/events";

    public CorefluxProperties {
        if (brokerUrl == null || brokerUrl.isBlank()) {
            brokerUrl = DEFAULT_BROKER_URL;
        } else {
            brokerUrl = brokerUrl.trim();
        }
        clientId = clientId == null ? "" : clientId.trim();
        username = username == null ? "" : username.trim();
        password = password == null ? "" : password;
        if (keepAliveSeconds < 5) {
            keepAliveSeconds = 20;
        }
        if (connectionTimeoutSeconds < 1) {
            connectionTimeoutSeconds = 5;
        }
        if (reconnectIntervalSeconds < 1) {
            reconnectIntervalSeconds = 5;
        }
        if (qos < 0 || qos > 2) {
            qos = 1;
        }
        if (liveBroadcastTopic == null || liveBroadcastTopic.isBlank()) {
            liveBroadcastTopic = DEFAULT_LIVE_TOPIC;
        } else {
            liveBroadcastTopic = liveBroadcastTopic.trim();
        }
        publicDataTopic = publicDataTopic == null ? "" : publicDataTopic.trim();
    }

    /** 校验 Broker 地址格式（允许 tcp:// 或 ssl://，显式 host 与有效端口）。 */
    public static void validateBrokerUrl(String brokerUrl) {
        if (brokerUrl == null || brokerUrl.isBlank()) {
            throw new IllegalArgumentException("Coreflux MQTT brokerUrl 不能为空");
        }
        URI uri;
        try {
            uri = URI.create(brokerUrl.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Coreflux MQTT brokerUrl 格式无效: " + brokerUrl, ex);
        }
        String scheme = uri.getScheme();
        if (!"tcp".equalsIgnoreCase(scheme) && !"ssl".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("Coreflux MQTT 仅支持 tcp:// 或 ssl:// 协议: " + brokerUrl);
        }
        if (uri.getHost() == null || uri.getHost().isBlank() || uri.getPort() < 1 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("Coreflux MQTT 地址必须包含有效主机和端口: " + brokerUrl);
        }
    }

    /** 生成每实例唯一的 MQTT clientId（最多 64 字符，仅包含字母数字与 -/_）。 */
    public static String resolveClientId(String configured, String hostnameOverride) {
        if (configured != null && !configured.isBlank()) {
            String clean = sanitizeId(configured);
            if (!clean.isEmpty()) {
                return clean.length() > 64 ? clean.substring(0, 64) : clean;
            }
        }
        String host = hostnameOverride;
        if (host == null || host.isBlank()) {
            host = System.getenv("HOSTNAME");
        }
        if (host == null || host.isBlank()) {
            try {
                host = InetAddress.getLocalHost().getHostName();
            } catch (Exception ignored) {
                host = "node";
            }
        }
        String cleanHost = sanitizeId(host);
        if (cleanHost.isEmpty()) {
            cleanHost = "node";
        }
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        String prefix = "scs-";
        int maxHostLen = 64 - prefix.length() - 1 - suffix.length();
        if (cleanHost.length() > maxHostLen) {
            cleanHost = cleanHost.substring(0, maxHostLen);
        }
        return prefix + cleanHost + "-" + suffix;
    }

    private static String sanitizeId(String raw) {
        return raw.trim().replaceAll("[^A-Za-z0-9_-]", "-").replaceAll("-{2,}", "-");
    }
}
