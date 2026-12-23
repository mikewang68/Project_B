package com.bproject.safety.module.interlock;

import static com.bproject.safety.module.interlock.PsmsPilotProtocol.PROFILE;

import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.service.AlertReviewService.Context;
import com.bproject.safety.module.alert.service.AlertReviewService.ContextSource;
import com.bproject.safety.module.alert.service.AlertReviewService.Section;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

@Component
@Profile(PROFILE)
final class PilotReviewContext implements ContextSource {
    private final PilotFenceAlerts fenceAlerts;
    private final PilotDtsView dts;
    private final PsmsPermitService psms;
    private final ObjectMapper mapper;
    private final int videoPort;
    private final HttpClient http = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .connectTimeout(Duration.ofSeconds(1)).version(HttpClient.Version.HTTP_1_1).build();

    PilotReviewContext(PilotFenceAlerts fenceAlerts, PilotDtsView dts, PsmsPermitService psms, ObjectMapper mapper,
                       @Value("${SCS_PSMS_SIM_VIDEO_PORT:0}") int videoPort) {
        if (videoPort < 0 || videoPort > 65_535) throw new IllegalArgumentException("视频索引模拟端口无效");
        this.fenceAlerts = fenceAlerts;
        this.dts = dts;
        this.psms = psms;
        this.mapper = mapper;
        this.videoPort = videoPort;
    }

    @Override
    public Optional<Context> find(DemoAlert alert) {
        JsonNode withdrawn = fenceAlerts.withdrawal(alert.dedupKey);
        if (withdrawn == null) return Optional.empty();
        String at = withdrawn.path("revoked_at").asText();
        ObjectNode snapshot = mapper.createObjectNode().put("capturedAt", at).put("deviceCode", alert.target)
                .put("permitId", withdrawn.path("permit_id").asText());
        snapshot.set("conditions", withdrawn.path("conditions"));
        var order = psms.recordedTimeline(withdrawn.path("task_id").asText(), withdrawn.path("task_revision").asInt(),
                withdrawn.path("trace_id").asText());
        var cameras = dts.event(alert).path("camera_refs");
        return Optional.of(new Context(Section.available(order), Section.available(snapshot),
                videos(cameras, Instant.parse(at))));
    }

    private Section videos(JsonNode cameraIds, Instant trigger) {
        if (cameraIds.isEmpty()) return Section.unavailable("该区域暂无关联摄像机");
        Instant from = trigger.minusSeconds(15);
        Instant to = trigger.plusSeconds(30);
        ObjectNode index = mapper.createObjectNode().put("from", from.toString()).put("to", to.toString());
        var cameras = index.putArray("cameras");
        boolean available = false;
        for (JsonNode camera : cameraIds) {
            String id = camera.asText();
            JsonNode clip = lookup(id, from, to);
            if (clip == null) {
                cameras.addObject().put("cameraId", id).put("status", "UNAVAILABLE")
                        .put("reason", "视频索引模拟端未返回匹配片段");
            } else {
                cameras.add(clip);
                available = true;
            }
        }
        return available ? Section.available(index) : new Section("UNAVAILABLE", "暂无匹配的视频片段", index);
    }

    private JsonNode lookup(String cameraId, Instant from, Instant to) {
        if (videoPort == 0) return null;
        URI uri = UriComponentsBuilder.fromUriString("http://127.0.0.1:" + videoPort + "/video-index")
                .queryParam("camera_id", cameraId).queryParam("from", from).queryParam("to", to).build().encode().toUri();
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(1)).GET().build();
        var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            var response = pending.get(1, TimeUnit.SECONDS);
            if (response.statusCode() != 200) return null;
            JsonNode clip = mapper.readTree(response.body());
            if (clip == null || !cameraId.equals(clip.path("cameraId").asText()) || !clip.path("clipId").isTextual()
                    || !from.equals(Instant.parse(clip.path("from").asText()))
                    || !to.equals(Instant.parse(clip.path("to").asText()))) return null;
            return mapper.createObjectNode().put("cameraId", cameraId).put("status", "AVAILABLE")
                    .put("clipId", clip.path("clipId").asText()).put("from", from.toString()).put("to", to.toString())
                    .put("simulated", true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | ExecutionException | TimeoutException | java.time.format.DateTimeParseException e) {
            return null;
        } finally {
            pending.cancel(true);
        }
        return null;
    }
}
