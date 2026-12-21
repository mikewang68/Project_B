import { apiFetch } from './http'

export interface PsmsInboundLine {
  lineId: string; goodCode: string; goodName?: string; unit: string; plannedQty: number; receivedQty: number; remainingQty: number
  batchCode?: string; supplierCode?: string; specification?: string
}
export interface PsmsInboundTask {
  taskId: string; version: number; planId: string; workOrderId: string; companyCode: string; ownerCode: string
  expectedArrivalAt: string; status: string; warehouseCode?: string; wmsOrderCode?: string; wmsOrderId?: number
  lastSequence: number; lines: PsmsInboundLine[]; deliveryState: string; deliveryError?: string
  planContext?: { planBatchNo: string; trainNo: string; trackNo: string }
  arrangement?: { leaderName: string; members: string[]; note?: string; arrangedBy: string;
    arrangedAt: string; locations: PlannedLocation[] }
}
export interface PlannedLocation { lineId: string; locationCode: string }
export interface ArrangementOptions {
  warehouseCode: string; ownerCode: string; locationCodes: string[]
  staff: { id: number; name: string; username: string }[]
}
export interface ArrangementRequest {
  leaderId: number; memberIds: number[]; locations: PlannedLocation[]; note?: string
}
const root = '/api/v1/stockin/psms-tasks'
export const listPsmsInboundTasks = () => apiFetch<PsmsInboundTask[]>(root)
export const loadArrangementOptions = (taskId: string) =>
  apiFetch<ArrangementOptions>(`${root}/${encodeURIComponent(taskId)}/arrangement-options`)
async function post(taskId: string, action: string, data: unknown) {
  const csrf = await apiFetch<{ headerName: string; token: string }>('/api/v1/auth/csrf')
  return apiFetch<PsmsInboundTask>(`${root}/${encodeURIComponent(taskId)}/${action}`, {
    method: 'POST', data, headers: { [csrf.headerName]: csrf.token },
  })
}
export const confirmPsmsInbound = (taskId: string, warehouseCode: string, ownerCode: string, arrangement?: ArrangementRequest) =>
  post(taskId, 'confirm', { warehouseCode, ownerCode, arrangement })
export const retryPsmsInboundDelivery = (taskId: string) => post(taskId, 'retry-delivery', {})
