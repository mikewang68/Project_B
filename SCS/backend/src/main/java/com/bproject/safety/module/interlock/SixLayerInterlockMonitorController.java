package com.bproject.safety.module.interlock;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.module.ops.model.OpsEventLog;
import com.bproject.safety.module.ops.repository.OpsEventLogRepository;
import com.bproject.safety.support.demo.DemoFeatureGuard;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 六层安全联锁节点在线监视接口（规格书 5.2 / 5.6）。
 *
 * <p>仅提供状态查询、节点状态上报与演示模拟接口；不提供关闭、旁路、屏蔽联锁的任何入口。</p>
 */
@RestController
@Tag(name = "六层安全联锁监视", description = "六层安全联锁节点在线状态归一化、异常告警与留痕监视（只读边界）")
public class SixLayerInterlockMonitorController {

    private final SixLayerMonitorService service;
    private final OpsEventLogRepository opsLogRepository;
    private final DemoFeatureGuard demoGuard;

    @Autowired
    public SixLayerInterlockMonitorController(SixLayerMonitorService service,
                                              OpsEventLogRepository opsLogRepository,
                                              DemoFeatureGuard demoGuard) {
        this.service = service;
        this.opsLogRepository = opsLogRepository;
        this.demoGuard = demoGuard;
    }

    @GetMapping("/api/v1/interlock-nodes/overview")
    @Operation(summary = "六层联锁节点监视总览（按层分组、统计与只读边界声明）")
    public SixLayerMonitorService.Overview overview(@RequestParam(required = false) String layer,
                                                    @RequestParam(required = false) String state) {
        return service.overview(layer, state);
    }

    @GetMapping("/api/v1/interlock-nodes")
    @Operation(summary = "六层联锁节点列表（支持层级、状态、设备过滤）")
    public Map<String, Object> list(@RequestParam(required = false) String layer,
                                    @RequestParam(required = false) String state,
                                    @RequestParam(required = false) String deviceCode) {
        List<SixLayerMonitorService.NodeView> nodes = service.list(layer, state, deviceCode);
        return Map.of("list", nodes, "total", nodes.size(), "nodeTimeoutSeconds", service.nodeTimeoutSeconds());
    }

    @GetMapping("/api/v1/interlock-nodes/events")
    @Operation(summary = "六层联锁节点最近状态变更与告警事件台账")
    public Map<String, Object> events(@RequestParam(required = false) Integer limit) {
        List<SixLayerMonitorService.EventItem> events = service.recentEvents(limit);
        return Map.of("list", events, "total", events.size());
    }

    @GetMapping("/api/v1/interlock-nodes/ops-logs")
    @Operation(summary = "六层联锁节点运维事件留痕（持久化 ops_event_log）")
    public Map<String, Object> opsLogs(@RequestParam(required = false) Integer limit) {
        int max = limit == null || limit <= 0 ? 50 : Math.min(limit, 200);
        // 按联锁事件类型精确查询后再合并截断，避免被全站其他运维日志挤空
        List<OpsEventLog> abnormal = opsLogRepository.recent(max, null, null, "INTERLOCK_NODE_ABNORMAL", null, null);
        List<OpsEventLog> recover = opsLogRepository.recent(max, null, null, "INTERLOCK_NODE_RECOVER", null, null);
        List<OpsEventLog> merged = new java.util.ArrayList<>(abnormal.size() + recover.size());
        merged.addAll(abnormal);
        merged.addAll(recover);
        merged.sort((a, b) -> {
            if (a.ts == null && b.ts == null) return 0;
            if (a.ts == null) return 1;
            if (b.ts == null) return -1;
            return b.ts.compareTo(a.ts);
        });
        List<OpsEventLog> logs = merged.size() <= max ? merged : merged.subList(0, max);
        return Map.of("list", logs, "total", logs.size());
    }

    /** 机器凭据 / 命名机器来源上报入口（PLC 网关或设备控制层采集网关调用）。 */
    @PostMapping("/api/v1/ingest/interlock-node")
    @Operation(summary = "上报六层联锁节点状态（机器凭据或命名机器来源）")
    public Map<String, Object> ingest(@RequestBody(required = false) IngestRequest body) {
        List<SixLayerMonitorService.NodeReport> items = body == null || body.nodes() == null
                ? List.of() : body.nodes();
        SixLayerMonitorService.ApplyResult res = service.apply(items, body == null ? null : body.source());
        return Map.of(
                "applied", res.applied(),
                "ignored", res.ignored(),
                "source", body != null && body.source() != null ? body.source() : "unknown",
                "boundary", "SCS 仅监视与记录，不下发任何联锁复位或控制指令");
    }

    /** 已授权登录用户转发上报入口（用于设备控制层网关对接调试或内网网关注册上报）。 */
    @PostMapping("/api/v1/interlock-nodes/report")
    @Operation(summary = "登录授权用户上报联锁节点状态（网关转发）")
    public Map<String, Object> report(@RequestBody(required = false) IngestRequest body) {
        List<SixLayerMonitorService.NodeReport> items = body == null || body.nodes() == null
                ? List.of() : body.nodes();
        SixLayerMonitorService.ApplyResult res = service.apply(items, body == null ? null : body.source());
        return Map.of("applied", res.applied(), "ignored", res.ignored(),
                "source", body != null && body.source() != null ? body.source() : "user-report");
    }

    /** 演示模拟接口（受 app.demo.simulator-enabled 保护）：模拟某台设备某层联锁节点离线/异常/被屏蔽/恢复。 */
    @PostMapping("/api/v1/interlock-nodes/simulate")
    @Operation(summary = "模拟六层联锁节点监视场景（Demo：offline / fault / shielded / trip / recover）")
    public SixLayerMonitorService.NodeView simulate(@RequestBody(required = false) SimulateRequest body) {
        demoGuard.requireSimulator();
        String deviceCode = body != null && body.deviceCode() != null && !body.deviceCode().isBlank()
                ? body.deviceCode().trim().toUpperCase() : "CRANE-01";
        String rawLayer = body != null && body.layer() != null && !body.layer().isBlank()
                ? body.layer().trim() : SixLayerInterlock.L5;
        var layerDef = SixLayerInterlock.findLayer(rawLayer);
        if (layerDef == null) {
            throw ApiException.badRequest("不支持的联锁层级: " + rawLayer);
        }
        String layer = layerDef.code();
        String shortLayer = layer.substring(0, 2);
        String scenario = body != null && body.scenario() != null ? body.scenario().trim().toLowerCase() : "shielded";
        String state = switch (scenario) {
            case "offline" -> SixLayerInterlock.OFFLINE;
            case "fault" -> SixLayerInterlock.FAULT;
            case "shielded" -> SixLayerInterlock.SHIELDED;
            case "trip" -> SixLayerInterlock.TRIPPED;
            case "recover" -> SixLayerInterlock.ACTIVE;
            default -> throw ApiException.badRequest("不支持的联锁监视模拟场景: " + scenario);
        };
        String detail = switch (scenario) {
            case "shielded" -> "监视发现该层联锁被外部旁路/屏蔽（严重违规，需立即现场核查）";
            case "offline" -> "节点心跳中断，无法确认联锁在线状态";
            case "fault" -> "联锁信号异常或状态不一致，保护可靠性下降";
            case "trip" -> "本地 PLC 联锁触发保护动作（设备侧执行保护，平台仅监视）";
            default -> "联锁节点已恢复在线正常状态（历史告警按闭环流程人工复核）";
        };
        String nodeCode = deviceCode.toUpperCase() + ":" + shortLayer;
        var report = new SixLayerMonitorService.NodeReport(
                nodeCode, deviceCode, layer, state, null, detail, "simulator", null);
        SixLayerMonitorService.ApplyResult res = service.apply(List.of(report), "simulator");
        if (res.applied() == 0) {
            throw ApiException.unprocessable("模拟上报未生效: " + res.ignored());
        }
        return service.list(null, null, deviceCode.toUpperCase()).stream()
                .filter(n -> n.nodeCode().equalsIgnoreCase(nodeCode))
                .findFirst().orElse(null);
    }

    public record IngestRequest(String source, List<SixLayerMonitorService.NodeReport> nodes) {}

    public record SimulateRequest(String deviceCode, String layer, String scenario) {}
}
