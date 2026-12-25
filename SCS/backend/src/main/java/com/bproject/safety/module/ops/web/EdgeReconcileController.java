package com.bproject.safety.module.ops.web;

import com.bproject.safety.module.ops.service.EdgeIngestReconcileService;
import com.bproject.safety.module.ops.service.EdgeIngestReconcileService.BatchReport;
import com.bproject.safety.module.ops.service.EdgeIngestReconcileService.BatchRequest;
import com.bproject.safety.support.demo.DemoFeatureGuard;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * ★9.5 断网补传接收侧核验接口（幂等去重 / 时序校对 / 一致性核验记录）。
 *
 * <p>只做接收侧校验、去重、留痕与查询，不下发任何控制指令（★1.3.1）。
 * 真实提交批次走机器 ingest 通道或登录通道；演示场景拆分为独立 {@code /simulate} 端点，
 * 严格受 {@link DemoFeatureGuard} 保护且与生产 {@code ops_event_log} / {@code audit_event} 完全隔离。</p>
 */
@RestController
@RequestMapping("/api/v1/edge/reconcile")
@Tag(name = "断网补传核验", description = "接收侧幂等去重、时序校对与一致性核验记录（★9.5）")
public class EdgeReconcileController {

    private final EdgeIngestReconcileService service;
    private final DemoFeatureGuard demoGuard;

    public EdgeReconcileController(EdgeIngestReconcileService service, DemoFeatureGuard demoGuard) {
        this.service = service;
        this.demoGuard = demoGuard;
    }

    @PostMapping("/batches")
    @Operation(summary = "提交补传批次：执行幂等去重、时序校对并生成一致性核验记录")
    public BatchReport submit(@RequestBody BatchRequest body) {
        return service.submit(body);
    }

    @PostMapping("/simulate")
    @Operation(summary = "演示模拟补传场景（受 app.demo.simulator-enabled 保护，绝不污染生产审计链与运维表）")
    public BatchReport simulate(@RequestBody(required = false) SimulateRequest body) {
        demoGuard.requireSimulator();
        String scene = body == null || body.scene() == null ? "normal" : body.scene();
        return service.simulateScenario(scene);
    }

    @GetMapping("/batches")
    @Operation(summary = "查询补传核验记录列表与 SLA 汇总")
    public Map<String, Object> list(@RequestParam(required = false) Integer limit) {
        boolean simEnabled = demoGuard.isSimulatorEnabled();
        List<BatchReport> list = service.list(limit, simEnabled);
        return Map.of("list", list, "sla", service.slaSummary(), "simulatorEnabled", simEnabled);
    }

    @GetMapping("/batches/{batchId}")
    @Operation(summary = "查询单批补传核验记录")
    public BatchReport detail(@PathVariable String batchId) {
        return service.find(batchId, demoGuard.isSimulatorEnabled())
                .orElseThrow(() -> com.bproject.safety.common.error.ApiException.notFound("核验记录不存在: " + batchId));
    }

    public record SimulateRequest(String scene) {}
}
