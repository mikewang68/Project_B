package com.bproject.safety.module.psms;

import com.bproject.safety.module.alert.model.AlertEvidence;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.service.AlertReviewService.Context;
import com.bproject.safety.module.alert.service.AlertReviewService.ContextSource;
import com.bproject.safety.module.alert.service.AlertReviewService.Section;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.WorkOrderTimelineView;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 将 S1 工艺工序时间轴接入 SCS 事件复盘包（{@code GET /api/v1/alerts/{id}/review-pack}）。
 *
 * <p>仅当告警显式携带工单号（如 {@code TL-GY...} 或 {@code TASK:...}）或关联到当前在制工单设备时注入，
 * 未关联工单的常规告警返回 {@link Optional#empty()}，保持既有复盘包行为不变。</p>
 */
@Component
@ConditionalOnProperty(name = "app.psms-integration.enabled", havingValue = "true")
public class PsmsReviewContextSource implements ContextSource {

    private static final Pattern TASK_ID_PATTERN = Pattern.compile("(?:TASK:|\\b)(TL-GY[A-Za-z0-9_-]{2,64}|WO-[A-Za-z0-9_-]{2,64})");

    private final PsmsActiveOrderService activeOrders;

    public PsmsReviewContextSource(PsmsActiveOrderService activeOrders) {
        this.activeOrders = activeOrders;
    }

    @Override
    public Optional<Context> find(DemoAlert alert) {
        if (alert == null) {
            return Optional.empty();
        }
        Optional<String> taskIdOpt = extractTaskId(alert);
        if (taskIdOpt.isEmpty() && alert.target != null) {
            taskIdOpt = activeOrders.findActiveTaskIdByDevice(alert.target);
        }
        if (taskIdOpt.isEmpty()) {
            return Optional.empty();
        }
        String taskId = taskIdOpt.get();
        WorkOrderTimelineView timeline = activeOrders.queryTimeline(taskId);
        Section workOrderSection;
        if ("CONNECTED".equals(timeline.connectionStatus())) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("taskId", timeline.taskId());
            payload.put("ledgerRevision", timeline.ledgerRevision());
            payload.put("archivedFromActiveList", timeline.archivedFromActiveList());
            payload.put("queriedAt", timeline.queriedAt());
            payload.put("timeline", timeline.events());
            workOrderSection = Section.available(payload);
        } else {
            workOrderSection = Section.unavailable("工艺工序时间轴暂不可用：" + timeline.connectionNote());
        }

        Section snapshot = alert.evidence == null
                ? Section.unavailable("该事件未记录设备触发证据")
                : Section.available(alert.evidence);
        Section videos = alert.evidence instanceof AlertEvidence.AiEvidence ai
                && ai.snapshotUrl() != null && !ai.snapshotUrl().isBlank()
                ? Section.available(Map.of("snapshots", List.of(ai.snapshotUrl())))
                : Section.unavailable("该事件暂无已关联的视频索引");
        return Optional.of(new Context(workOrderSection, snapshot, videos));
    }

    static Optional<String> extractTaskId(DemoAlert alert) {
        String firstDetail = alert.timeline != null && !alert.timeline.isEmpty()
                ? nonNull(alert.timeline.get(0).text()) : "";
        for (String candidate : List.of(
                nonNull(alert.dedupKey),
                nonNull(alert.title),
                nonNull(alert.ruleId),
                firstDetail)) {
            Matcher matcher = TASK_ID_PATTERN.matcher(candidate);
            if (matcher.find()) {
                return Optional.of(matcher.group(1));
            }
        }
        return Optional.empty();
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }
}
