package com.bproject.safety.module.alert.service;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.module.alert.model.AlertEvidence;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.DeviceCodeNormalizer;
import com.bproject.safety.module.alert.model.TimelineEvent;
import com.bproject.safety.module.alert.model.TreatmentRecord;
import com.bproject.safety.module.alert.repository.AlertQuery;
import com.bproject.safety.module.alert.repository.AlertRepository;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

@Service
public class AlertReviewService {
    private static final int EXPORT_LIMIT = 1000;
    private final AlertRepository alerts;
    private final ObjectProvider<ContextSource> contextSource;
    /** 视频索引适配层（可选）：向后兼容地补充公共视频函数入参字段，不改变原有字段与语义。 */
    private final ObjectProvider<com.bproject.safety.module.video.VideoSegmentService> videoSegments;

    public AlertReviewService(AlertRepository alerts, ObjectProvider<ContextSource> contextSource) {
        this(alerts, contextSource, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AlertReviewService(AlertRepository alerts, ObjectProvider<ContextSource> contextSource,
                              @org.springframework.lang.Nullable
                              ObjectProvider<com.bproject.safety.module.video.VideoSegmentService> videoSegments) {
        this.alerts = alerts;
        this.contextSource = contextSource;
        this.videoSegments = videoSegments;
    }

    public byte[] export(AlertQuery query) {
        List<DemoAlert> rows = alerts.filterRecent(query, EXPORT_LIMIT + 1);
        if (rows.size() > EXPORT_LIMIT) {
            throw ApiException.unprocessable("台账超过 1000 条，请缩小时间或设备范围");
        }
        StringBuilder csv = new StringBuilder("\uFEFF");
        row(csv, "事件号", "事件类型", "设备", "区域", "告警", "等级", "状态", "发生时间", "确认人", "确认时间",
                "责任人", "派单时间", "处理人", "处置时间", "处置措施", "处置结果", "复核人", "关闭时间", "复核结论");
        for (DemoAlert a : rows) {
            TreatmentRecord treatment = a.treatment;
            row(csv, a.id, a.eventType, a.target, a.area, a.title, a.getRisk(), a.getStatus(), a.occurredAt,
                    a.confirmUser, eventAt(a, "CONFIRMED"), a.assignee, eventAt(a, "ASSIGNED"),
                    treatment == null ? null : treatment.handler(), eventAt(a, "TREATMENT_SUBMITTED"),
                    treatment == null || treatment.measures() == null ? null : String.join("、", treatment.measures()),
                    treatment == null ? null : treatment.result(), a.reviewUser, a.closedAt, a.reviewNote);
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    public ReviewPack review(String eventId) {
        DemoAlert a = alerts.findById(eventId).orElseThrow(() -> ApiException.notFound("告警不存在: " + eventId));
        Section handling = Section.available(new Handling(a.getStatus(), a.assignee, a.timeline, a.treatment,
                a.reviewUser, a.reviewNote, a.closedAt));
        String normalizedDevice = DeviceCodeNormalizer.normalize(a.target);
        String reviewDeviceCode = normalizedDevice != null ? normalizedDevice : a.target;
        Optional<Context> context = contextSource.stream().map(source -> source.find(a))
                .flatMap(Optional::stream).findFirst();
        if (context.isPresent()) {
            Context linked = context.get();
            return new ReviewPack(a.id, a.eventType, reviewDeviceCode, a.occurredAt,
                    linked.workOrder(), linked.deviceSnapshot(), handling,
                    enrichVideoIndex(linked.videoIndex(), a));
        }
        Section snapshot = a.evidence == null ? Section.unavailable("该事件未记录设备触发证据")
                : Section.available(a.evidence);
        Section videos = a.evidence instanceof AlertEvidence.AiEvidence ai && ai.snapshotUrl() != null
                && !ai.snapshotUrl().isBlank()
                ? Section.available(Map.of("snapshots", List.of(ai.snapshotUrl())))
                : Section.unavailable("该事件暂无已关联的视频索引");
        return new ReviewPack(a.id, a.eventType, reviewDeviceCode, a.occurredAt,
                Section.unavailable("该事件未关联工单"), snapshot, handling, enrichVideoIndex(videos, a));
    }

    /**
     * 向后兼容增强 videoIndex：保留 Section 的 status / reason 以及 data 内全部原有字段，
     * 仅追加公共视频函数入参字段（systemCode / cameraCode / startTime / endTime / streamUrl /
     * playbackAvailable / sourceStatus / fallbackHint / attributionFallback）。
     */
    private Section enrichVideoIndex(Section original, DemoAlert alert) {
        if (original == null) {
            return original;
        }
        var service = videoSegments == null ? null : videoSegments.getIfAvailable();
        if (service == null) {
            return original;
        }
        try {
            String normalizedDevice = DeviceCodeNormalizer.normalize(alert.target);
            Object enriched = service.enrichReviewVideoIndex(original.data(),
                    normalizedDevice != null ? normalizedDevice : alert.target, alert.occurredAt);
            return new Section(original.status(), original.reason(), enriched);
        } catch (RuntimeException ex) {
            return original;
        }
    }

    private static OffsetDateTime eventAt(DemoAlert alert, String type) {
        return alert.timeline.stream().filter(item -> type.equals(item.eventType()) && item.at() != null)
                .map(TimelineEvent::at).reduce((earlier, later) -> later).orElse(null);
    }

    private static void row(StringBuilder csv, Object... cells) {
        csv.append(java.util.Arrays.stream(cells).map(AlertReviewService::cell).collect(Collectors.joining(",")))
                .append("\r\n");
    }

    private static String cell(Object value) {
        String text = value == null ? "" : value.toString();
        if (text.stripLeading().matches("(?s)^[=+@-].*") || text.startsWith("\t") || text.startsWith("\r")) {
            text = "'" + text;
        }
        return '"' + text.replace("\"", "\"\"") + '"';
    }

    public interface ContextSource {
        Optional<Context> find(DemoAlert alert);
    }

    public record Context(Section workOrder, Section deviceSnapshot, Section videoIndex) {}

    public record Section(String status, String reason, Object data) {
        public static Section available(Object data) { return new Section("AVAILABLE", null, data); }
        public static Section unavailable(String reason) { return new Section("UNAVAILABLE", reason, null); }
    }

    public record Handling(String status, String assignee, List<TimelineEvent> timeline, TreatmentRecord treatment,
                           String reviewer, String reviewNote, OffsetDateTime closedAt) {}

    public record ReviewPack(String eventId, String eventType, String deviceCode, OffsetDateTime occurredAt,
                             Section workOrder, Section deviceSnapshot, Section handling, Section videoIndex) {}
}
