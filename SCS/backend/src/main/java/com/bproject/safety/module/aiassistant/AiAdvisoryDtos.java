package com.bproject.safety.module.aiassistant;

import java.time.Instant;
import java.util.List;

/**
 * SCS 只读 AI 辅助分析 DTO 定义（严格遵守 ★1.3.1 / ★9.3.2 边界与密钥零泄漏红线）。
 */
public final class AiAdvisoryDtos {

    public static final String ADVISORY_DISCLAIMER = "AI 辅助分析建议，仅供参考，不参与联锁判定或设备控制";

    private AiAdvisoryDtos() {
    }

    /** 只读辅助分析可选输入（所有字段均可选）。 */
    public record AiAdvisoryRequest(
            String focus,
            String projectId,
            String regionId,
            Boolean includeExternal) {
    }

    /** 脱敏运行态查询响应（严禁包含任何 apiKey 明文）。 */
    public record AiAssistantStatusResponse(
            boolean configured,
            boolean enabled,
            boolean ready,
            boolean advisoryOnly,
            String provider,
            String model,
            long configVersion,
            String effectiveScope,
            String runtimeSource,
            boolean apiKeyConfigured,
            String apiKeyMasked,
            String apiKeyLast4,
            String updatedAt,
            Instant lastSyncedAt,
            Instant lastCheckedAt,
            Long lastLatencyMs,
            String lastError,
            String disclaimer) {
    }

    /** 只读 AI 辅助分析/摘要统一结构化响应。 */
    public record AiAdvisoryResponse(
            String status,
            boolean advisoryOnly,
            String targetType,
            String targetId,
            String summary,
            List<String> recommendations,
            String model,
            Long configVersion,
            String provider,
            String runtimeSource,
            Long latencyMs,
            String generatedAt,
            String disclaimer,
            String errorCode,
            String errorMessage) {
    }
}
