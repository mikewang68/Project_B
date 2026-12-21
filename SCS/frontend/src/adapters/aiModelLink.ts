/**
 * AI 模型管理目录编号 ↔ AI 事件运行时模型名映射（与后端 AiModelMapping 保持一致）。
 * 模型管理台账记录稳定编号 MODEL-*，AI 识别事件记录边缘推理运行时模型名。
 */
const MODEL_RUNTIME_PREFIXES: Record<string, string[]> = {
  'MODEL-YOLO-PPE-01': ['PPE-Detection'],
  'MODEL-YOLO-DANGER-02': ['Zone-Intrusion', 'Fence-Guard'],
}

function startsWithIgnoreCase(value: string, prefix: string): boolean {
  return value.slice(0, prefix.length).toLowerCase() === prefix.toLowerCase()
}

/** 运行时模型名 → 模型管理目录编号；无法归类时返回 undefined。 */
export function canonicalModelIdForRuntime(runtimeModel?: string): string | undefined {
  const name = runtimeModel?.trim()
  if (!name) return undefined
  for (const [id, prefixes] of Object.entries(MODEL_RUNTIME_PREFIXES)) {
    if (prefixes.some((prefix) => startsWithIgnoreCase(name, prefix))) return id
  }
  return undefined
}

/** 路由查询中的模型值（模型编号或运行时模型名）归一为模型管理编号。 */
export function resolveAiModelId(value?: string): string | undefined {
  const raw = value?.trim()
  if (!raw) return undefined
  return raw.startsWith('MODEL-') ? raw : canonicalModelIdForRuntime(raw) ?? raw
}

/** 该模型目录条目是否有可关联的 AI 识别事件族。 */
export function modelHasRuntimeEvents(modelId: string): boolean {
  return Boolean(MODEL_RUNTIME_PREFIXES[modelId])
}
