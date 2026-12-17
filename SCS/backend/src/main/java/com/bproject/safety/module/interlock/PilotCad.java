package com.bproject.safety.module.interlock;

import static com.bproject.safety.module.interlock.PsmsPilotProtocol.PROFILE;

import com.bproject.safety.module.collision.model.CollisionRiskLevels;
import com.bproject.safety.module.collision.model.DemoCollisionDevice;
import com.bproject.safety.module.collision.model.SensorHealth;
import com.bproject.safety.module.collision.service.CollisionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import java.io.IOException;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

@Component
@Profile(PROFILE)
@Order(6)
final class PilotCad implements ApplicationRunner {
    static final String VERSION = "CAD-ZSB-V1.1";
    final JsonNode anchors;
    final JsonNode pairs;
    private final JsonNode devices;
    private final CollisionService collision;

    PilotCad(ObjectMapper mapper, CollisionService collision) throws IOException {
        this.collision = collision;
        try (var input = new ClassPathResource("db/interlock/" + VERSION + ".json").getInputStream()) {
            anchors = mapper.readTree(input);
        }
        JsonNode equipment = anchors.path("pilot_stage1_equipment_and_interlocks");
        devices = equipment.path("devices");
        pairs = equipment.path("anti_collision_pairs");
    }

    @Override
    public void run(ApplicationArguments arguments) {
        for (JsonNode pair : pairs) {
            if (!pair.path("pilot_stage1").asBoolean()) continue;
            JsonNode first = device(pair.path("device_a").asText());
            JsonNode second = device(pair.path("device_b").asText());
            collision.registerSimulationPair(pair.path("pair_id").asText(),
                    simulationDevice(first, second), simulationDevice(second, first));
        }
    }

    JsonNode device(String code) {
        for (JsonNode item : devices) {
            if (item.path("dts_model_node_id").asText().equals(code)) return item;
        }
        return MissingNode.getInstance();
    }

    JsonNode pair(String id) {
        for (JsonNode item : pairs) {
            if (item.path("pair_id").asText().equals(id)) return item;
        }
        return MissingNode.getInstance();
    }

    private DemoCollisionDevice simulationDevice(JsonNode anchor, JsonNode other) {
        if (anchor.isMissingNode() || other.isMissingNode()) {
            throw new IllegalStateException("首联防撞对未绑定 CAD 设备");
        }
        DemoCollisionDevice device = new DemoCollisionDevice();
        device.id = anchor.path("dts_model_node_id").asText();
        device.name = anchor.path("name").asText();
        device.type = "龙门吊";
        device.area = anchor.path("zone_code").asText();
        device.status = "待命";
        device.radarStatus = "待测";
        device.riskCode = CollisionRiskLevels.SAFE;
        device.healthCode = SensorHealth.UNCERTAIN;
        device.relatedEquipmentId = other.path("dts_model_node_id").asText();
        device.relatedEquipment = other.path("name").asText();
        return device;
    }
}
