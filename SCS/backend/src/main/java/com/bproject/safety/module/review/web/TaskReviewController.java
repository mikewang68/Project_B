package com.bproject.safety.module.review.web;

import com.bproject.safety.module.review.TaskReviewService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 以 TaskID 为主线的只读复盘接口（规格书 2.6 / 8.3 / 议题四）。
 *
 * <p>只提供查询：不下发驱动/停机指令、不读写安全保护寄存器（★1.3.1）。
 * 权限对齐告警复盘包 {@code GET /api/v1/alerts/{id}/review-pack}（{@code safety:module:alert:view}）。</p>
 */
@RestController
@RequestMapping("/api/v1/review/tasks")
@Tag(name = "任务复盘", description = "以工单号（TaskID）为主线串起任务、工序、告警与操作日志的只读复盘")
public class TaskReviewController {

    private final TaskReviewService service;

    public TaskReviewController(TaskReviewService service) {
        this.service = service;
    }

    @GetMapping("/{taskId}/timeline")
    @Operation(summary = "按工单号查询合并只读时间轴（任务/许可/告警/操作/审计/外部工序）")
    public TaskReviewService.TaskTimeline timeline(
            @PathVariable String taskId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Boolean includeExternal) {
        return service.timeline(taskId, from, to, limit, includeExternal);
    }

    @GetMapping("/{taskId}/review-pack")
    @Operation(summary = "按工单号查询任务复盘包（任务概要 + 关联告警复盘摘要 + 只读时间轴 + 视频索引汇总）")
    public TaskReviewService.TaskReviewPack reviewPack(
            @PathVariable String taskId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Boolean includeExternal) {
        return service.reviewPack(taskId, from, to, limit, includeExternal);
    }
}
