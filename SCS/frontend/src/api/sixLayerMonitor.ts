import { apiRequest, postJson } from './http'

export interface InterlockNodeView {
  nodeCode: string
  deviceCode: string
  layerCode: string
  layerNo: number
  layerName: string
  state: string
  stateLabel: string
  shielded: boolean
  detail?: string
  source?: string
  lastReportAt?: string
  offlineSince?: string
  alertId?: string
  lastChangeAt?: string
}

export interface InterlockLayerSummary {
  layerCode: string
  layerNo: number
  name: string
  description: string
  total: number
  normal: number
  abnormal: number
  offline: number
  shielded: number
  nodes: InterlockNodeView[]
}

export interface InterlockMonitorOverview {
  boundaryNote: string
  totalNodes: number
  normal: number
  abnormal: number
  offline: number
  shielded: number
  openAlerts: number
  layers: InterlockLayerSummary[]
}

export interface InterlockNodeEvent {
  time: string
  nodeCode: string
  layerName: string
  fromState: string
  toState: string
  riskCode: string
  message: string
  alertId?: string
}

export const sixLayerMonitorApi = {
  overview: (params?: { layer?: string | undefined; state?: string | undefined }) => {
    const search = new URLSearchParams()
    if (params?.layer) search.set('layer', params.layer)
    if (params?.state) search.set('state', params.state)
    const qs = search.toString()
    return apiRequest<InterlockMonitorOverview>(`/interlock-nodes/overview${qs ? `?${qs}` : ''}`)
  },
  events: (limit = 30) =>
    apiRequest<{ list: InterlockNodeEvent[]; total: number }>(`/interlock-nodes/events?limit=${limit}`),
  simulate: (payload: { deviceCode: string; layer: string; scenario: 'offline' | 'fault' | 'shielded' | 'trip' | 'recover' }) =>
    postJson<InterlockNodeView>('/interlock-nodes/simulate', payload),
}
