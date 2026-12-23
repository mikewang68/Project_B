import type { LivePosition, PersonnelListResponse, PersonnelRecord, PersonnelStats, TrackPoint } from '@/types/personnel'
import { isMapPoint, mapPerson as mapPersonnelPoint } from './overview'

/** 后端人员 DTO（字段与 DemoPersonnel 对齐，braceletId 对应前端 bracelet） */
export interface PersonnelDto {
  id: string
  jobNo: string
  name: string
  team: string
  area: string
  braceletId?: string
  bracelet?: string
  battery: number
  status?: string
  braceletStatus?: string
  positioningQuality?: string
  reportedAt?: string
  positionSource?: PersonnelRecord['positionSource']
  risk: string
  state: string
  x?: number | null
  y?: number | null
  coordinate?: string
  distanceToday: number
  alertsToday: number
  lastUpdated?: string
  activeAlertIds?: string[]
}

function num(v: unknown, fallback = 0): number {
  return typeof v === 'number' && Number.isFinite(v) ? v : fallback
}

/** 后端人员 → 前端 PersonnelRecord（集中兜底，禁止组件各写一套映射） */
export function mapPerson(dto: unknown): PersonnelRecord {
  const d = (dto ?? {}) as PersonnelDto
  const point = mapPersonnelPoint(d)
  return {
    ...point,
    jobNo: point.jobNo ?? '',
    bracelet: point.bracelet ?? point.braceletId ?? '',
    braceletId: point.braceletId ?? point.bracelet,
    battery: num(d.battery),
    coordinate: d.coordinate ?? '',
    distanceToday: num(d.distanceToday),
    alertsToday: num(d.alertsToday),
    activeAlertIds: Array.isArray(d.activeAlertIds) ? d.activeAlertIds : undefined,
  }
}

export function mapPersonnelList(dto: unknown): PersonnelListResponse {
  const d = (dto ?? {}) as { stats?: Partial<PersonnelStats>; list?: unknown[] }
  const stats: PersonnelStats = {
    online: d.stats?.online ?? 0,
    abnormal: d.stats?.abnormal ?? 0,
    bandOffline: d.stats?.bandOffline ?? 0,
    lowBattery: d.stats?.lowBattery ?? 0,
  }
  return { stats, list: Array.isArray(d.list) ? d.list.map(mapPerson) : [] }
}

export function mapTrack(dto: unknown): TrackPoint[] {
  const d = (dto ?? {}) as { points?: TrackPoint[] }
  const result: TrackPoint[] = []
  let gap = false
  for (const point of Array.isArray(d.points) ? d.points : []) {
    if (!isMapPoint(point)) {
      gap = result.length > 0
      continue
    }
    const { x, y, time } = point
    result.push({ x, y, time: time ?? '', ...(gap ? { breakBefore: true } : {}) })
    gap = false
  }
  return result
}

export function mapLivePositions(dto: unknown): LivePosition[] {
  const d = (dto ?? {}) as { list?: LivePosition[] }
  return Array.isArray(d.list)
    ? d.list.filter(isMapPoint).map((p) => ({ ...p, battery: num(p.battery) }))
    : []
}
