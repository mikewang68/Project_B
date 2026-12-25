import { apiRequest } from './http'

/** 复盘时间轴节点分类（与后端 TaskReviewService 保持一致）。 */
export type TaskTimelineCategory = 'TASK' | 'PERMIT' | 'ALERT' | 'OPERATION' | 'AUDIT' | 'EXTERNAL'

export interface TaskTimelineItem {
  at: string | null
  seq: number
  category: TaskTimelineCategory
  type: string
  title: string
  detail: string
  refId: string | null
  source: string
}

export interface TaskTimelineSummary {
  eventCount: number
  alertCount: number
  operationCount: number
  startAt: string | null
  endAt: string | null
}

export interface TaskAlertBrief {
  alertId: string
  title: string
  risk: string
  status: string
  occurredAt: string | null
  deviceCode: string | null
  area: string | null
  eventType: string | null
  source: string | null
}

export interface TaskTimelineResult {
  taskId: string
  generatedAt: string
  readonly: boolean
  summary: TaskTimelineSummary
  alerts: TaskAlertBrief[]
  operations: TaskTimelineItem[]
  timeline: TaskTimelineItem[]
  warnings: string[]
}

export interface TaskAlertPackSummary {
  alertId: string
  eventType: string | null
  deviceCode: string | null
  occurredAt: string | null
  workOrderStatus: string | null
  deviceSnapshotStatus: string | null
  handlingStatus: string | null
  videoIndexStatus: string | null
  detailPath: string
}

export interface TaskVideoIndexEntry {
  alertId: string
  status: string | null
  reason: string | null
  data: unknown
}

export interface TaskReviewPack {
  taskId: string
  generatedAt: string
  readonly: boolean
  task: Record<string, unknown>
  alerts: TaskAlertPackSummary[]
  timeline: TaskTimelineResult
  videoIndex: TaskVideoIndexEntry[]
  warnings: string[]
}

export interface TaskReviewQuery {
  from?: string | undefined
  to?: string | undefined
  limit?: number | undefined
  includeExternal?: boolean | undefined
}

function toQuery(q: TaskReviewQuery): string {
  const s = new URLSearchParams()
  if (q.from?.trim()) s.set('from', q.from.trim())
  if (q.to?.trim()) s.set('to', q.to.trim())
  if (q.limit) s.set('limit', String(q.limit))
  if (q.includeExternal !== undefined) s.set('includeExternal', String(q.includeExternal))
  const text = s.toString()
  return text ? `?${text}` : ''
}

/** 只读复盘接口：仅 GET，绝不发送任何控制写请求（★1.3.1）。 */
export const taskReviewApi = {
  timeline: (taskId: string, query: TaskReviewQuery = {}) =>
    apiRequest<TaskTimelineResult>(`/review/tasks/${encodeURIComponent(taskId)}/timeline${toQuery(query)}`),
  reviewPack: (taskId: string, query: TaskReviewQuery = {}) =>
    apiRequest<TaskReviewPack>(`/review/tasks/${encodeURIComponent(taskId)}/review-pack${toQuery(query)}`),
}
