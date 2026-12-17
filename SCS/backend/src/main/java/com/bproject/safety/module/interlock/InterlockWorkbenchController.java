package com.bproject.safety.module.interlock;

import static com.bproject.safety.module.interlock.PsmsPilotProtocol.*;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.ScsCentralScope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile(PROFILE)
@RequestMapping("/api/v1/interlocks")
final class InterlockWorkbenchController {
    private static final Set<String> EVENTS = Set.of("ASSESSMENT", "ISSUED", "REVOKED", "COMPLETED",
            "RECOVERY_REVIEWED", "RECONCILIATION", "RECONCILED", "STARTED", "ACKNOWLEDGED", "SILO_SWITCH");
    private final PsmsPermitService psms;
    private final PilotWorkChains chains;
    private final PilotFenceAlerts fenceAlerts;
    private final JsonNode exercise;

    InterlockWorkbenchController(PsmsPermitService psms, PilotWorkChains chains, PilotFenceAlerts fenceAlerts,
                                 ObjectMapper mapper, @Value("${SCS_PSMS_SIM_WORKBENCH_RECORD:}") String record)
            throws IOException {
        this.psms = psms;
        this.chains = chains;
        this.fenceAlerts = fenceAlerts;
        exercise = record.isBlank() ? JsonNodeFactory.instance.missingNode() : mapper.readTree(Path.of(record).toFile());
    }

    @GetMapping("/overview")
    Map<String, Object> overview() {
        requireSiteScope();
        return Map.of("simulated", true, "lines", List.of(
                line("G", "钢材铁路入库"), line("T", "钢材公路出库"),
                line("B", "粉煤灰铁路入仓"), line("C", "粉煤灰罐车装车出库")));
    }

    @GetMapping("/lines/{line}")
    ObjectNode detail(@PathVariable String line, @RequestParam(required = false) String taskId,
                      @RequestParam(required = false) String runId) {
        requireSiteScope();
        if (!line.matches("[GTBC]")) throw ApiException.badRequest("作业链编号无效");
        if (runId != null) {
            if (!runId.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
                throw ApiException.badRequest("仿真会话编号无效");
            verifyTaskId(taskId);
            var response = chains.exchange(runId, line, "GET", "/api/v1/safety/tasks/" + taskId + "/timeline",
                    PSMS, JsonNodeFactory.instance.objectNode(), PsmsPilotController.trace());
            if (response.getStatusCode().value() == 404) throw ApiException.notFound("仿真会话中没有该工单");
            if (!response.getStatusCode().is2xxSuccessful() || !(response.getBody() instanceof ObjectNode body))
                throw ApiException.badRequest("找不到相应仿真时间线");
            return compact(body).put("line", line).put("data_source", "LIVE_SIMULATION");
        }
        JsonNode recorded = exercise.path("processes").path(line);
        if (recorded instanceof ObjectNode saved && (taskId == null || taskId.equals(saved.path("task_id").asText()))) {
            return compact(saved.deepCopy()).put("line", line).put("data_source", "RECORDED_SIMULATION");
        }
        if (!"G".equals(line)) throw ApiException.notFound("请提供该作业链的仿真会话和工单号");
        verifyTaskId(taskId);
        ObjectNode result = psms.monitor(taskId).put("line", line).put("data_source", "LIVE_SIMULATION");
        result.set("alerts", fenceAlerts.forTask(taskId));
        return result;
    }

    private Map<String, String> line(String code, String title) {
        String task = exercise.path("processes").path(code).path("task_id").asText("");
        return Map.of("code", code, "title", title, "recordedTaskId", task);
    }

    private static ObjectNode compact(ObjectNode body) {
        var events = JsonNodeFactory.instance.arrayNode();
        body.path("events").forEach(event -> {
            if (EVENTS.contains(event.path("event").asText()) || event.hasNonNull("reconciliation_id")) events.add(event);
        });
        body.set("events", events);
        return body;
    }

    private static void verifyTaskId(String taskId) {
        if (taskId == null || !taskId.matches("[A-Za-z0-9_.-]{1,128}"))
            throw ApiException.badRequest("请输入有效工单号");
    }

    private static void requireSiteScope() {
        var context = ScsCentralScope.current();
        if (context == null || "ALL".equals(context.scopeMode().name())) return;
        if ("DENY".equals(context.scopeMode().name()) || context.activeScope().stream().noneMatch(scope ->
                PROJECT.equals(scope.projectId()) && REGION.equals(scope.regionId()))) throw PsmsPermitService.forbidden();
    }
}
