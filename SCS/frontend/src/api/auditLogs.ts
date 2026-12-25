import { apiRequest } from './http'
import { downloadFile } from './download'

export interface AuditLogRecord {
  id: string
  origin: 'BUSINESS' | 'OPS'
  time: string
  actorType: string
  actorId: string
  actionCode: string
  deviceCode?: string
  entityType: string
  entityId: string
  traceId?: string
  summary: string
  eventHash?: string
  previousHash?: string
  taskId?: string
}

export interface AuditLogQueryResult {
  total: number
  page: number
  pageSize: number
  list: AuditLogRecord[]
  sourceStats: Record<string, string>
}

export interface AuditIntegrityReport {
  valid: boolean
  checkedCount: number
  firstBrokenId?: string
  detail: string
  verifiedAt: string
  truncated?: boolean
}

export interface AuditFilter {
  actor?: string | undefined
  device?: string | undefined
  action?: string | undefined
  origin?: string | undefined
  taskId?: string | undefined
  from?: string | undefined
  to?: string | undefined
  page?: number | undefined
  pageSize?: number | undefined
}

function toQuery(f: AuditFilter, includePaging: boolean): string {
  const s = new URLSearchParams()
  if (f.actor?.trim()) s.set('actor', f.actor.trim())
  if (f.device?.trim()) s.set('device', f.device.trim())
  if (f.action?.trim()) s.set('action', f.action.trim())
  if (f.origin) s.set('origin', f.origin)
  if (f.taskId?.trim()) s.set('taskId', f.taskId.trim())
  if (f.from?.trim()) s.set('from', f.from.trim())
  if (f.to?.trim()) s.set('to', f.to.trim())
  if (includePaging) {
    if (f.page) s.set('page', String(f.page))
    if (f.pageSize) s.set('pageSize', String(f.pageSize))
  }
  return s.toString()
}

export const auditLogApi = {
  list: (filter: AuditFilter) =>
    apiRequest<AuditLogQueryResult>(`/ops/audit-logs?${toQuery(filter, true)}`),
  integrity: () => apiRequest<AuditIntegrityReport>('/ops/audit-logs/integrity'),
  exportCsv: async (filter: AuditFilter) => {
    const blob = await apiRequest(`/ops/audit-logs/export?${toQuery(filter, false)}`,
      { headers: { Accept: 'text/csv' } }, (r) => r.blob())
    downloadFile(blob, 'audit-logs.csv')
  },
}
