package com.bproject.safety.module.ops.web;

import com.bproject.safety.module.ops.service.AuditLogService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 审计与操作日志检索、CSV 导出与哈希链完整性核验接口（规格书 10.2 / ★2.5.2）。
 */
@RestController
@RequestMapping("/api/v1/ops/audit-logs")
@Tag(name = "审计日志", description = "按操作人/设备/时间段检索审计与操作日志、导出 CSV、核验哈希链完整性")
public class AuditLogController {

    private final AuditLogService service;

    public AuditLogController(AuditLogService service) {
        this.service = service;
    }

    @GetMapping
    @Operation(summary = "按操作人/设备/操作类型/工单号/时间段检索审计日志（分页）")
    public AuditLogService.AuditQueryResult list(
            @RequestParam(required = false) String actor,
            @RequestParam(required = false) String device,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String origin,
            @RequestParam(required = false) String taskId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize) {
        return service.query(actor, device, action, origin, taskId, from, to, page, pageSize);
    }

    @GetMapping(value = "/export", produces = "text/csv;charset=UTF-8")
    @Operation(summary = "导出审计日志 CSV（UTF-8 BOM，导出行为自动留痕）")
    public ResponseEntity<byte[]> export(
            @RequestParam(required = false) String actor,
            @RequestParam(required = false) String device,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String origin,
            @RequestParam(required = false) String taskId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        byte[] bytes = service.exportCsv(actor, device, action, origin, taskId, from, to);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=audit-logs.csv")
                .header("X-Content-Type-Options", "nosniff")
                .body(bytes);
    }

    @GetMapping("/integrity")
    @Operation(summary = "核验防篡改审计哈希链完整性（previous_hash / event_hash 连续性与重算，支持可选 ?taskId= 按单号核验）")
    public AuditLogService.IntegrityReport integrity(
            @RequestParam(required = false) String taskId) {
        return service.verifyIntegrity(taskId);
    }
}
