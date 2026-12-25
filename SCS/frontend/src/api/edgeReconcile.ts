import { apiRequest, postJson } from './http'

/** 补传批次内的单条事件（occurredAt 必填 ISO-8601）。 */
export interface EdgeReconcileItem {
  eventId?: string | undefined
  deviceCode?: string | undefined
  type?: string | undefined
  occurredAt: string
  receivedAt?: string | undefined
  sequence?: number | undefined
  batchId?: string | undefined
  payload?: unknown
}

export interface EdgeReconcileBatchRequest {
  source?: string | undefined
  batchId?: string | undefined
  nodeId?: string | undefined
  items: EdgeReconcileItem[]
  expectedCount?: number | undefined
  expectedDigest?: string | undefined
  startedAt?: string | undefined
}

export interface EdgeReconcileItemResult {
  eventId: string | null
  deviceCode: string | null
  classification: string
  reason: string | null
  lagMs: number | null
  sequence: number | null
  dedupKey: string | null
}

export interface EdgeReconcileBatch {
  batchId: string
  source: string
  expectedCount: number
  receivedCount: number
  acceptedCount: number
  duplicateCount: number
  outOfOrderCount: number
  rejectedCount: number
  missingCount: number
  missingRanges: string[]
  payloadDigest: string
  expectedDigest: string | null
  digestMatch: boolean | null
  consistent: boolean
  startedAt: string
  completedAt: string
  replayDurationMs: number
  slaMet: boolean
  items: EdgeReconcileItemResult[]
  warnings: string[]
  simulated?: boolean
}

export type EdgeReconcileDemoScene = 'normal' | 'duplicate' | 'missing'

export interface EdgeReconcileListResponse {
  list: EdgeReconcileBatch[]
  sla: Record<string, number>
  simulatorEnabled?: boolean
}

/** 只读核验查询 + 批次提交 + 受 DemoFeatureGuard 保护的独立演示接口（不下发任何控制指令）。 */
export const edgeReconcileApi = {
  submit: (body: EdgeReconcileBatchRequest) =>
    postJson<EdgeReconcileBatch>('/edge/reconcile/batches', body),
  simulate: (scene: EdgeReconcileDemoScene) =>
    postJson<EdgeReconcileBatch>('/edge/reconcile/simulate', { scene }),
  list: (limit = 20) =>
    apiRequest<EdgeReconcileListResponse>(`/edge/reconcile/batches?limit=${limit}`),
  detail: (batchId: string) =>
    apiRequest<EdgeReconcileBatch>(`/edge/reconcile/batches/${encodeURIComponent(batchId)}`),
}
