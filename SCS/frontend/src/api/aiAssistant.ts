import { apiRequest, postJson } from './http'

/** 大模型代理只读分析接口请求超时（毫秒）：适配 Qwen3.8-27B 响应耗时。 */
const AI_ADVISORY_TIMEOUT_MS = 60_000

export type AiAdvisoryStatus = 'SUCCESS' | 'DISABLED' | 'UNAVAILABLE' | 'DEGRADED'

export interface AiAssistantStatus {
  configured: boolean
  enabled: boolean
  ready: boolean
  advisoryOnly: boolean
  provider: string | null
  model: string | null
  configVersion: number
  effectiveScope: string | null
  runtimeSource: string | null
  apiKeyConfigured: boolean
  apiKeyMasked: string | null
  apiKeyLast4: string | null
  updatedAt: string | null
  lastSyncedAt: string | null
  lastCheckedAt: string | null
  lastLatencyMs: number | null
  lastError: string | null
  disclaimer: string
}

export interface AiAdvisoryRequest {
  focus?: string | undefined
  includeExternal?: boolean | undefined
}

export interface AiAdvisoryResponse {
  status: AiAdvisoryStatus
  advisoryOnly: boolean
  targetType: 'ALERT' | 'AI_EVENT' | 'TASK_REVIEW'
  targetId: string
  summary: string | null
  recommendations: string[]
  model: string | null
  configVersion: number | null
  provider: string | null
  runtimeSource: string | null
  latencyMs: number | null
  generatedAt: string
  disclaimer: string
  errorCode: string | null
  errorMessage: string | null
}

/**
 * 平台统一大模型只读辅助分析客户端（★1.3.1 / ★9.3.2）：
 * 仅提供只读摘要与人工处置建议，不触发联锁判定或设备控制。
 */
export const aiAssistantApi = {
  status: () => apiRequest<AiAssistantStatus>('/ai-assistant/status'),

  alertAdvice: (alertId: string, body: AiAdvisoryRequest = {}) =>
    postJson<AiAdvisoryResponse>(
      `/ai-assistant/alerts/${encodeURIComponent(alertId)}/advice`,
      body,
      { timeoutMs: AI_ADVISORY_TIMEOUT_MS },
    ),

  aiEventAdvice: (eventId: string, body: AiAdvisoryRequest = {}) =>
    postJson<AiAdvisoryResponse>(
      `/ai-assistant/ai-events/${encodeURIComponent(eventId)}/advice`,
      body,
      { timeoutMs: AI_ADVISORY_TIMEOUT_MS },
    ),

  taskSummary: (taskId: string, body: AiAdvisoryRequest = {}) =>
    postJson<AiAdvisoryResponse>(
      `/ai-assistant/tasks/${encodeURIComponent(taskId)}/summary`,
      body,
      { timeoutMs: AI_ADVISORY_TIMEOUT_MS },
    ),
}
