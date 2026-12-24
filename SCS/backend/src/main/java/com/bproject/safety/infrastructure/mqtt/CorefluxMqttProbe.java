package com.bproject.safety.infrastructure.mqtt;

import com.bproject.safety.infrastructure.health.InfrastructureProbe;
import com.bproject.safety.infrastructure.health.ProbeResult;
import org.springframework.stereotype.Component;

/** Coreflux MQTT 健康探针：未启用返回 DISABLED（不阻断就绪），启用后反映实时连接状态。 */
@Component
public class CorefluxMqttProbe implements InfrastructureProbe {

    private final CorefluxMqttGateway gateway;

    public CorefluxMqttProbe(CorefluxMqttGateway gateway) {
        this.gateway = gateway;
    }

    @Override
    public String componentName() {
        return "mqtt";
    }

    @Override
    public ProbeResult probe() {
        if (!gateway.isEnabled()) {
            return ProbeResult.disabled("Coreflux MQTT 未启用 (app.coreflux.enabled=false)");
        }
        return gateway.isConnected()
                ? ProbeResult.up("connected clientId=" + gateway.clientId() + " broker=" + gateway.brokerUrl())
                : ProbeResult.down(gateway.lastErrorOrDefault("Coreflux MQTT 未连接"));
    }
}
