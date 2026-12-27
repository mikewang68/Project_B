package com.bproject.safety.module.projection.mobile;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsRequestActor;
import com.bproject.safety.module.alert.dto.AlertRequests.ConfirmRequest;
import com.bproject.safety.module.alert.model.AlertEvidence.MetricEvidence;
import com.bproject.safety.module.alert.model.AlertEvidence.MetricItem;
import com.bproject.safety.module.alert.model.AlertPhoto;
import com.bproject.safety.module.alert.model.DecisionSources;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.service.AlertPhotoStore;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.alert.service.AlertService.NewRiskAlert;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
public class MobileFieldController {
    private static final Set<String> HAZARD_TYPES = Set.of("人员安全隐患", "设备安全隐患", "作业区域异常");
    private final AlertService alerts;
    private final AlertPhotoStore photos;

    public MobileFieldController(AlertService alerts, AlertPhotoStore photos) {
        this.alerts = alerts;
        this.photos = photos;
    }

    @PostMapping(value = "/api/v1/mobile/attachments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public AlertPhoto upload(@RequestParam MultipartFile file, @RequestParam(required = false) String eventId)
            throws IOException {
        if (eventId != null) alerts.get(eventId);
        return photos.upload(file, eventId);
    }

    @GetMapping("/api/v1/alerts/{id}/photos/{photoId}")
    public ResponseEntity<Resource> photo(@PathVariable String id, @PathVariable String photoId) {
        DemoAlert event = alerts.get(id);
        List<AlertPhoto> treatment = event.treatment == null ? List.of() : event.treatment.photos();
        List<AlertPhoto> report = event.evidence instanceof MetricEvidence metric ? metric.photos() : List.of();
        AlertPhoto match = Stream.concat(treatment.stream(), report.stream())
                .filter(item -> item.id().equals(photoId)).findFirst()
                .orElseThrow(() -> ApiException.notFound("该告警没有此照片"));
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(match.contentType())).contentLength(match.size())
                .cacheControl(CacheControl.noStore()).header("X-Content-Type-Options", "nosniff").body(photos.resource(match));
    }

    @PostMapping("/api/v1/mobile/hazards")
    public DemoAlert report(@RequestBody HazardReport request) {
        String reportId = required(request.clientReportId(), "填报编号", 36);
        if (!reportId.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            throw ApiException.unprocessable("填报编号须为 UUID");
        String area = required(request.area(), "区域", 64);
        String device = required(request.deviceCode(), "设备编号", 96);
        String type = required(request.eventType(), "异常类型", 32);
        if (!HAZARD_TYPES.contains(type)) throw ApiException.unprocessable("未知的异常类型");
        String description = required(request.description(), "现场情况", 600);
        List<AlertPhoto> attached = photos.resolve(request.photoIds(), null);
        if (attached.isEmpty()) throw ApiException.unprocessable("请上传现场照片");
        String subject = AlertPhotoStore.actorId();
        String operator = ScsRequestActor.displayName().orElse(subject);
        var evidence = new MetricEvidence("system-metric", List.of(new MetricItem("填报人", operator, "ok"),
                new MetricItem("区域", area, "ok"), new MetricItem("设备编号", device, "ok")), description, attached);
        String reportKey = UUID.nameUUIDFromBytes((subject + ":" + reportId).getBytes(StandardCharsets.UTF_8)).toString();
        var draft = new NewRiskAlert("现场上报", "MOBILE_HAZARD:" + reportKey,
                type + " · " + device, type, RiskLevels.WARNING, area, device, null, null, DecisionSources.MANUAL,
                "MOBILE_HAZARD", null, 0, evidence, operator + " 提交现场异常", "等待调度确认");
        var actor = ScsCentralScope.current();
        var scope = actor != null && actor.activeScope().size() == 1 ? actor.activeScope().get(0) : null;
        DemoAlert created = alerts.createRiskAlert(draft, scope);
        if (created != null && !attached.isEmpty()) {
            photos.bindToAlert(attached.stream().map(AlertPhoto::id).toList(), created.id);
        }
        return created;
    }

    @PostMapping("/api/v1/mobile/incidents/{id}/confirm")
    public DemoAlert confirm(@PathVariable String id,
                             @RequestHeader(value = "Idempotency-Key", required = false) String idemKey) {
        return alerts.confirm(id, new ConfirmRequest(null), idemKey);
    }

    private static String required(String value, String field, int max) {
        if (value == null || value.isBlank() || value.strip().length() > max) {
            throw ApiException.unprocessable(field + "为空或超出长度限制");
        }
        return value.strip();
    }

    public record HazardReport(String clientReportId, String area, String deviceCode, String eventType,
                               String description, List<String> photoIds) {}
}
