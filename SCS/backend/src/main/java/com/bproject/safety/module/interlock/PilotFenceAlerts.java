package com.bproject.safety.module.interlock;

import static com.bproject.safety.module.interlock.PsmsPilotProtocol.DEVICE;
import static com.bproject.safety.module.interlock.PsmsPilotProtocol.FENCE;
import static com.bproject.safety.module.interlock.PsmsPilotProtocol.PROFILE;

import com.bproject.safety.module.alert.model.AlertEvidence.MetricEvidence;
import com.bproject.safety.module.alert.model.AlertEvidence.MetricItem;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.alert.service.AlertService.NewRiskAlert;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile(PROFILE)
class PilotFenceAlerts {
    private final PsmsPilotStore store;
    private final AlertService alerts;
    private record Published(JsonNode withdrawal, String eventId) {}
    private final Map<String, Published> published = new HashMap<>();

    PilotFenceAlerts(PsmsPilotStore store, AlertService alerts) {
        this.store = store;
        this.alerts = alerts;
    }

    @Scheduled(fixedDelay = 1_000)
    public void publish() {
        // Reuse committed withdrawal messages so publishing cannot roll back a permit withdrawal.
        store.zoneIntrusionRevocations().forEach(this::publish);
    }

    private synchronized void publish(JsonNode notice) {
        String key = "PSMS_FENCE:" + notice.path("message_id").asText();
        if (published.containsKey(key)) return;
        var evidence = MetricEvidence.system(List.of(
                new MetricItem("工单编号", notice.path("task_id").asText(), "warn"),
                new MetricItem("已撤回许可", notice.path("permit_id").asText(), "danger"),
                new MetricItem("追踪编号", notice.path("trace_id").asText(), "warn")),
                "模拟采集发现钢材交接区有人员或物体占用，SCS 已撤回跨门许可。");
        var alert = alerts.createRiskAlert(new NewRiskAlert("人员安全", key, "模拟钢材交接区占用", "围栏触发",
                RiskLevels.SEVERE, "钢材交接区", DEVICE, null, null, "FENCE", FENCE, null, 0, evidence,
                "仿真信号触发围栏告警", "等待现场核查"));
        published.put(key, new Published(notice, alert.id));
    }

    synchronized JsonNode withdrawal(String dedupKey) {
        Published match = published.get(dedupKey);
        return match == null ? null : match.withdrawal();
    }

    synchronized ArrayNode forTask(String taskId) {
        var result = JsonNodeFactory.instance.arrayNode();
        published.values().stream().filter(row -> taskId.equals(row.withdrawal().path("task_id").asText()))
                .sorted(java.util.Comparator.comparing(Published::eventId)).forEach(row -> result.addObject()
                        .put("event_id", row.eventId())
                        .put("permit_id", row.withdrawal().path("permit_id").asText())
                        .put("trace_id", row.withdrawal().path("trace_id").asText()));
        return result;
    }
}
