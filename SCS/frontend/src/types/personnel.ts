import type { PersonnelPoint } from './overview'

export interface PersonnelRecord extends PersonnelPoint {
  jobNo: string
  bracelet: string
  coordinate: string
  distanceToday: number
  alertsToday: number
  activeAlertIds?: string[] | undefined
}

export interface TrackPoint {
  breakBefore?: boolean
  x: number
  y: number
  time: string
}

/** 人员列表顶部统计（GET /personnel → stats） */
export interface PersonnelStats {
  online: number
  abnormal: number
  bandOffline: number
  lowBattery: number
}

export interface PersonnelListResponse {
  stats: PersonnelStats
  list: PersonnelRecord[]
}

export interface LivePosition {
  id: string
  x: number
  y: number
  area: string
  battery: number
  risk: string
  state: string
  ts: string
}

export interface PersonnelConfig {
  refreshIntervalMs: number
  frequencyHz: number
  defaultBufferDistance: number
  qualityThreshold: string
  supportedIntervals: number[]
}

export interface UwbStationHealth {
  summary: {
    total: number
    online: number
    minSnrDb: number | null
    allClockSynced: boolean
  }
  stations: {
    stationId: string
    online: boolean
    clockSynced: boolean
    snrDb: number
    powerOk: boolean
    tagCount: number
    lastSeen: string
  }[]
}
