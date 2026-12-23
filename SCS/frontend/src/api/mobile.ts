import { apiRequest, postJson } from './http'
import type { AlertEvent, AlertPhoto } from '@/types/alert'

/** 移动端首页投影（Alert 聚合，无独立数据源） */
export interface MobileHomeItem {
  id: string
  title: string
  risk: string
  area: string
  target: string
  time: string
  status: string
  mobileStage: string | null
  assignee: string
  occurredAt: string | null
}
export interface MobileHome {
  userName: string
  role: string
  team: string
  shift: string
  pending: number
  handling: number
  urgent: number
  closedToday: number
  pendingItems: MobileHomeItem[]
  handlingItems: MobileHomeItem[]
}

export const mobileApi = {
  getHome: () => apiRequest<MobileHome>('/mobile/home'),
  uploadPhoto(file: File, eventId?: string) {
    const body = new FormData()
    body.set('file', file)
    if (eventId) body.set('eventId', eventId)
    return apiRequest<AlertPhoto>('/mobile/attachments', { method: 'POST', body })
  },
  reportHazard: (payload: { clientReportId: string; area: string; deviceCode: string; eventType: string;
    description: string; photoIds: string[] }) => postJson<AlertEvent>('/mobile/hazards', payload),
  confirm: (id: string) => postJson<AlertEvent>('/mobile/incidents/' + encodeURIComponent(id) + '/confirm'),
  // 接单 / 到场的操作人不写死：不传 handler，后端以会话主体（真实登录人）记录审计
  /** 移动端接单：mobileStage → ACCEPTED，主状态保持待处理 */
  accept: (id: string, handler?: string) =>
    postJson<AlertEvent>(`/mobile/incidents/${encodeURIComponent(id)}/accept`, { handler }),
  /** 移动端确认到场：ACCEPTED → ARRIVED */
  arrive: (id: string, handler?: string) =>
    postJson<AlertEvent>(`/mobile/incidents/${encodeURIComponent(id)}/arrive`, { handler }),
}
