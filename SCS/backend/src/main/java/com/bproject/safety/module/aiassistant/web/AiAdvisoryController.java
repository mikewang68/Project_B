package com.bproject.safety.module.aiassistant.web;

import com.bproject.safety.module.aiassistant.AiAdvisoryDtos.AiAdvisoryRequest;
import com.bproject.safety.module.aiassistant.AiAdvisoryDtos.AiAdvisoryResponse;
import com.bproject.safety.module.aiassistant.AiAdvisoryDtos.AiAssistantStatusResponse;
import com.bproject.safety.module.aiassistant.AiAdvisoryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * SCS 只读 AI 辅助分析接口（对接平台统一大模型代理 Qwen3.8-27B）。
 *
 * <p>严格遵守 ★1.3.1 / ★9.3.2 边界：全部接口均为只读分析与处置建议，绝不介入实时联锁判定、
 * 绝不下发任何设备控制或停机指令；所有响应均显式携带 {@code advisoryOnly=true} 与免责声明。</p>
 */
@RestController
@RequestMapping("/api/v1/ai-assistant")
@Tag(name = "AI 只读辅助分析", description = "告警处置建议、AI 复核建议与 TaskID 任务复盘智能摘要（仅只读辅助，不参与控制）")
public class AiAdvisoryController {

    private final AiAdvisoryService service;

    public AiAdvisoryController(AiAdvisoryService service) {
        this.service = service;
    }

    @GetMapping("/status")
    @Operation(summary = "查询平台统一大模型运行时脱敏状态（不含明文密钥）")
    public AiAssistantStatusResponse status(HttpServletResponse response) {
        applyNoStore(response);
        return service.status();
    }

    @PostMapping("/alerts/{alertId}/advice")
    @Operation(summary = "生成告警只读智能处置建议（仅供参考，不参与联锁判定或设备控制）")
    public AiAdvisoryResponse alertAdvice(
            @PathVariable String alertId,
            @RequestBody(required = false) AiAdvisoryRequest request,
            HttpServletResponse response) {
        applyNoStore(response);
        return service.adviseAlert(alertId, request);
    }

    @PostMapping("/ai-events/{eventId}/advice")
    @Operation(summary = "生成 AI 违规事件只读复核处置建议（仅供参考，不参与联锁判定或设备控制）")
    public AiAdvisoryResponse aiEventAdvice(
            @PathVariable String eventId,
            @RequestBody(required = false) AiAdvisoryRequest request,
            HttpServletResponse response) {
        applyNoStore(response);
        return service.adviseAiEvent(eventId, request);
    }

    @PostMapping("/tasks/{taskId}/summary")
    @Operation(summary = "生成 TaskID 任务复盘只读智能摘要（仅供参考，不参与联锁判定或设备控制）")
    public AiAdvisoryResponse taskSummary(
            @PathVariable String taskId,
            @RequestBody(required = false) AiAdvisoryRequest request,
            HttpServletResponse response) {
        applyNoStore(response);
        return service.summarizeTask(taskId, request);
    }

    private static void applyNoStore(HttpServletResponse response) {
        if (response != null) {
            response.setHeader("Cache-Control", "no-store, no-cache, must-revalidate");
            response.setHeader("Pragma", "no-cache");
        }
    }
}
