import { apiRequest, postJson, putJson } from './http'
import type { AlertEvent } from '@/types/alert'
import type { LivePosition, PersonnelConfig, PersonnelRecord, TrackPoint, UwbStationHealth } from '@/types/personnel'
import { mapLivePositions, mapPerson, mapPersonnelList, mapTrack } from '@/adapters/personnel'

/** 人员定位 API Client —— 对应后端 PersonnelController（/api/v1/personnel）。 */
export interface PersonnelQuery {
  [key: string]: unknown
  keyword?: string
  team?: string
  area?: string
  state?: string
  bracelet?: string
  onlyAbnormal?: boolean | undefined
}

function qs(params: Record<string, unknown>): string {
  const search = new URLSearchParams()
  Object.entries(params).forEach(([k, v]) => {
    if (v === undefined || v === null || v === '') return
    search.set(k, String(v))
  })
  const text = search.toString()
  return text ? `?${text}` : ''
}

export const personnelApi = {
  uwbStations: async (): Promise<UwbStationHealth> =>
    (await apiRequest('/personnel/uwb-stations')) as UwbStationHealth,

  list: async (query: PersonnelQuery = {}): Promise<ReturnType<typeof mapPersonnelList>> =>
    mapPersonnelList(await apiRequest(`/personnel${qs(query)}`)),

  detail: async (id: string): Promise<PersonnelRecord> =>
    mapPerson(await apiRequest(`/personnel/${encodeURIComponent(id)}`)),

  track: async (id: string, minutes = 30): Promise<TrackPoint[]> =>
    mapTrack(await apiRequest(`/personnel/${encodeURIComponent(id)}/track${qs({ minutes })}`)),

  live: async (area?: string): Promise<LivePosition[]> =>
    mapLivePositions(await apiRequest(`/personnel/live${qs({ area })}`)),

  alerts: async (id: string, limit = 10): Promise<AlertEvent[]> => {
    const raw = (await apiRequest(`/personnel/${encodeURIComponent(id)}/alerts${qs({ limit })}`)) as { list?: AlertEvent[] }
    return Array.isArray(raw.list) ? raw.list : []
  },

  remind: async (id: string, message?: string): Promise<{ sent: boolean; time: string; message: string }> =>
    postJson(`/personnel/${encodeURIComponent(id)}/remind`, { message }),

  reviewZoneRisk: async (id: string, note?: string): Promise<{
    personnelId: string
    status: string
    reviewedBy: string
    reviewedAt: string
    note?: string
    closedAlertIds: string[]
  }> => postJson(`/personnel/${encodeURIComponent(id)}/zone-review`, { note }),

  getConfig: async (): Promise<PersonnelConfig> =>
    (await apiRequest(`/personnel/config`)) as PersonnelConfig,

  updateConfig: async (config: { refreshIntervalMs: number; trackRetentionMinutes?: number }): Promise<PersonnelConfig> =>
    (await putJson(`/personnel/config`, config)) as PersonnelConfig,
}
