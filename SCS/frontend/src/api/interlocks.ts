import { apiRequest } from './http'

export type LineCode = 'G' | 'T' | 'B' | 'C'
export interface InterlockLine { code: LineCode; title: string; recordedTaskId: string }
export interface InterlockCondition {
  condition_key: string
  object_id?: string
  observed?: unknown
  result?: string
  reason_code?: string
  evidence_ref?: string
  fact_type?: string
  quality_code?: string
  ts_event?: string
}
export interface InterlockEvent {
  event_id?: string
  event_type?: string
  event?: string
  occurred_at?: string
  ts?: string
  action?: string
  step_id?: string
  action_instance_id?: string
  predecessor_receipt_ids?: string[]
  permit_id?: string
  receipt_id?: string
  conditions?: InterlockCondition[]
  evidence?: unknown
  evidence_refs?: string[]
  decision?: string
  result?: string
  reason_codes?: string[]
  blocking_reasons?: string[]
  reasons?: string[]
  physical_outcome?: string
}
export interface WorkOrderInspection {
  task_id: string
  line: LineCode
  task_revision?: number
  process_version?: number | string
  data_source: 'LIVE_SIMULATION' | 'RECORDED_SIMULATION'
  work_step?: string
  action_state?: string
  action_instance_id?: string
  observed_at?: string
  current_conditions?: InterlockCondition[]
  events: InterlockEvent[]
  permits?: {
    permit_id: string
    permit_revision: number
    permit_state: string
    recipient_ack_status?: Record<string, string>
    blocking_reasons?: string[]
    issued_at?: string
    valid_until?: string
    revoked_at?: string
  }[]
  resource_owners?: Record<string, unknown>
  verified_gate_receipts?: Record<string, unknown>
  alerts?: { event_id: string; permit_id: string; trace_id: string }[]
  door_owner?: string | null
  door_zone_occupied?: boolean
}

export const interlockApi = {
  overview: () => apiRequest<{ lines: InterlockLine[] }>('/interlocks/overview'),
  workOrder(line: LineCode, taskId: string, runId: string) {
    const query = new URLSearchParams()
    if (taskId.trim()) query.set('taskId', taskId.trim())
    if (runId.trim()) query.set('runId', runId.trim())
    return apiRequest<WorkOrderInspection>('/interlocks/lines/' + line + '?' + query.toString())
  },
}
