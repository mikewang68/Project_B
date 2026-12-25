import type {
  CollisionPairState,
  EquipmentPoint,
  MapCollisionPair,
  OverviewAlert,
  OverviewDistributionDto,
  OverviewMapDto,
  OverviewSummaryDto,
  OverviewTrendDto,
  PersonnelPoint,
  ZoneRiskStatus,
} from '@/types/overview'
import type { FenceRecord } from '@/types/fence'
import { validFenceBoundary } from '@/components/fence/fenceBoundary'

/**
 * 安全态势首页前后端适配层（唯一允许做字段/枚举兼容的地方）。
 * 告警口径来自后端真实聚合；人员/设备/围栏坐标为 Demo 底图，风险覆盖来自真实未关闭 Alert。
 */

const MARKER_STATES = ['normal', 'warning', 'danger', 'offline'] as const
const PAIR_STATES: readonly CollisionPairState[] = ['normal', 'warning', 'danger', 'uncertain', 'mitigated']
const PERSON_RISKS = ['正常', '关注', '高风险'] as const
const ZONE_STATUSES: readonly ZoneRiskStatus[] = ['NORMAL', 'IN_DANGER', 'IN_BUFFER', 'PENDING_REVIEW', 'BUFFER_RECOVERING']
const EQUIP_TYPES = ['crane', 'tipper', 'vehicle', 'camera'] as const

function hhmmss(iso: unknown): string {
  if (typeof iso !== 'string' || !iso) return ''
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return typeof iso === 'string' && iso.length <= 8 ? iso : ''
  return new Intl.DateTimeFormat('en-GB', {
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hour12: false,
    timeZone: 'Asia/Shanghai',
  }).format(d)
}

export function mapSummary(dto: unknown): OverviewSummaryDto {
  const d = (dto ?? {}) as Record<string, number | boolean>
  const num = (v: unknown) => (typeof v === 'number' && Number.isFinite(v) ? v : 0)
  return {
    onDuty: num(d.onDuty),
    deviceOnline: num(d.deviceOnline),
    deviceTotal: num(d.deviceTotal),
    activeAlerts: num(d.activeAlerts),
    processingAlerts: num(d.processingAlerts),
    urgentAlerts: num(d.urgentAlerts),
    severeAlerts: num(d.severeAlerts),
    pendingAi: num(d.pendingAi),
    riskyDevices: num(d.riskyDevices),
    onDutyDemo: Boolean(d.onDutyDemo),
    deviceDemo: Boolean(d.deviceDemo),
    riskyDevicesDemo: Boolean(d.riskyDevicesDemo),
  }
}

function text(value: unknown): string | undefined {
  return typeof value === 'string' && value.trim() ? value.trim() : undefined
}

/** 接收时刻必须有明确时区。保留原值和小数秒，不把展示文案或查询时间当上报。 */
function reportTime(value: unknown): string | undefined {
  const iso = text(value)
  if (!iso || !/^\d{4}-\d\d-\d\dT(?:[01]\d|2[0-3]):[0-5]\d(?::[0-5]\d(?:\.\d{1,9})?)?(?:Z|[+-]\d\d:\d\d)$/.test(iso)) return
  if (!Number.isFinite(Date.parse(iso))) return
  const day = iso.slice(0, 10)
  if (new Date(day).toISOString().startsWith(day)) return iso
}

export function mapPerson(input: unknown): PersonnelPoint {
  const d = (input ?? {}) as Record<string, unknown>
  const reportedAt = reportTime(d.reportedAt)
  const source = d.positionSource
  const positionSource = isMapPoint(d) && (source === 'snapshot' || source === 'expired' || (source === 'live' && reportedAt))
    ? source : 'unknown'
  const state = (typeof d.state === 'string' && (MARKER_STATES as readonly string[]).includes(d.state)
    ? d.state : 'normal') as PersonnelPoint['state']
  const risk = (typeof d.risk === 'string' && (PERSON_RISKS as readonly string[]).includes(d.risk)
    ? d.risk : '正常') as PersonnelPoint['risk']
  return {
    id: String(d.id ?? ''),
    name: String(d.name ?? ''),
    ...(typeof d.jobNo === 'string' && d.jobNo.trim() && { jobNo: d.jobNo }),
    ...(typeof d.bracelet === 'string' && d.bracelet.trim() && { bracelet: d.bracelet }),
    ...(typeof d.braceletId === 'string' && d.braceletId.trim() && { braceletId: d.braceletId }),
    team: String(d.team ?? ''),
    status: d.status === '在线' || d.status === '离线' ? d.status : '未知',
    braceletStatus: text(d.braceletStatus),
    positioningQuality: text(d.positioningQuality),
    lastUpdated: text(d.lastUpdated),
    reportedAt,
    positionSource,
    battery: Number(d.battery ?? 0),
    area: String(d.area ?? ''),
    risk,
    state,
    x: typeof d.x === 'number' ? d.x : NaN,
    y: typeof d.y === 'number' ? d.y : NaN,
    liveOverlay: Boolean(d.liveOverlay),
    ...(typeof d.zoneStatus === 'string' && (ZONE_STATUSES as readonly string[]).includes(d.zoneStatus)
      ? { zoneStatus: d.zoneStatus as ZoneRiskStatus } : {}),
    ...(text(d.zoneStatusLabel) ? { zoneStatusLabel: text(d.zoneStatusLabel) } : {}),
    ...(text(d.zoneFence) ? { zoneFence: text(d.zoneFence) } : {}),
    ...(typeof d.zoneRecoverInSeconds === 'number' && Number.isFinite(d.zoneRecoverInSeconds)
      ? { zoneRecoverInSeconds: d.zoneRecoverInSeconds } : {}),
    ...(typeof d.zoneReviewRequired === 'boolean' ? { zoneReviewRequired: d.zoneReviewRequired } : {}),
    ...(text(d.zoneLastReviewBy) ? { zoneLastReviewBy: text(d.zoneLastReviewBy) } : {}),
    ...(text(d.zoneLastReviewAt) ? { zoneLastReviewAt: text(d.zoneLastReviewAt) } : {}),
  }
}

export function mapEquipment(input: unknown): EquipmentPoint {
  const d = (input ?? {}) as Record<string, unknown>
  const type = (typeof d.type === 'string' && (EQUIP_TYPES as readonly string[]).includes(d.type)
    ? d.type : 'vehicle') as EquipmentPoint['type']
  const state = (typeof d.state === 'string' && (MARKER_STATES as readonly string[]).includes(d.state)
    ? d.state : 'normal') as EquipmentPoint['state']
  return {
    id: String(d.id ?? ''),
    name: String(d.name ?? ''),
    type,
    state,
    x: typeof d.x === 'number' ? d.x : NaN,
    y: typeof d.y === 'number' ? d.y : NaN,
    liveOverlay: Boolean(d.liveOverlay),
    ...(typeof d.lengthM === 'number' && Number.isFinite(d.lengthM) && d.lengthM > 0 ? { lengthM: d.lengthM } : {}),
    ...(typeof d.widthM === 'number' && Number.isFinite(d.widthM) && d.widthM > 0 ? { widthM: d.widthM } : {}),
    ...(text(d.status) ? { status: text(d.status) } : {}),
  }
}

/** 后端围栏投影 → SafetyMapCanvas 需要的 FenceRecord（补齐前端展示字段） */
export function mapFences(dto: unknown): FenceRecord[] {
  const d = (dto ?? {}) as OverviewMapDto
  if (!Array.isArray(d.fences)) return []
  return d.fences.flatMap<FenceRecord>((f) => {
    if (!f || !Array.isArray(f.polygon) || !f.polygon.every(isMapPoint) || !validFenceBoundary(f.polygon)) return []
    if (f.status != null && f.status !== '已生效' && f.status !== '未知') return []
    // 旧接口只提供轮廓和颜色，不能推断生效状态或缓冲距离。
    const tone = f.tone === 'danger' || f.tone === 'warning' || f.tone === 'normal' ? f.tone : 'temporary'
    const kind = f.kind === '危险区域' || f.kind === '设备区域' || f.kind === '临时围栏'
      || f.kind === '预警区域' || f.kind === '授权区域' ? f.kind : undefined
    const effective = f.status === '已生效' && kind !== undefined
    return [{
      id: f.id,
      name: f.name,
      kind: kind ?? (tone === 'danger' ? '危险区域' : '临时围栏'),
      tone,
      area: f.area,
      version: '—',
      status: effective ? '已生效' : '未知',
      bufferDistance: effective && typeof f.bufferDistance === 'number' && Number.isFinite(f.bufferDistance)
        && f.bufferDistance >= 0 ? f.bufferDistance : undefined,
      effectiveAt: '',
      expiresAt: '',
      teams: '',
      approver: '',
      edgeSynced: 0,
      edgeTotal: 0,
      polygon: f.polygon.map(({ x, y }) => ({ x, y })),
      ...(Array.isArray(f.holes) && f.holes.length
        ? {
            holes: f.holes
              .filter((ring): ring is Array<{ x: number; y: number }> => Array.isArray(ring) && ring.length >= 3 && ring.every(isMapPoint))
              .map((ring) => ring.map(({ x, y }) => ({ x, y }))),
          }
        : {}),
      nodes: [],
      ...(typeof f.dynamicActive === 'boolean' ? { dynamicActive: f.dynamicActive } : {}),
      ...(text(f.activeReason) ? { activeReason: text(f.activeReason) } : {}),
      ...(Array.isArray(f.linkedDeviceIds)
        ? { linkedDeviceIds: f.linkedDeviceIds.filter((id): id is string => typeof id === 'string' && id.trim().length > 0) }
        : {}),
    }]
  })
}

/** 不能把缺失坐标转换成零，地图边界上的零本身是有效坐标。 */
export function isMapPoint(value: unknown): value is { x: number; y: number } {
  if (!value || typeof value !== 'object') return false
  const { x, y } = value as Record<string, unknown>
  return typeof x === 'number' && x >= 0 && x <= 100 && typeof y === 'number' && y >= 0 && y <= 100
}

export function mapCollisionPair(input: unknown): MapCollisionPair | null {
  if (!input || typeof input !== 'object') return null
  const d = input as Record<string, unknown>
  const fromId = text(d.fromId)
  const toId = text(d.toId)
  if (!fromId || !toId) return null
  const state = (typeof d.state === 'string' && (PAIR_STATES as readonly string[]).includes(d.state)
    ? d.state : 'normal') as CollisionPairState
  const num = (v: unknown) => (typeof v === 'number' && Number.isFinite(v) ? v : undefined)
  const distance = num(d.distance)
  const relSpeed = num(d.relSpeed)
  const mitigationLabel = text(d.mitigationLabel)
  return {
    id: text(d.id) ?? `${fromId}:${toId}`,
    fromId,
    toId,
    distance,
    relSpeed,
    direction: text(d.direction),
    risk: text(d.risk) ?? (state === 'mitigated' ? (mitigationLabel ?? '空间安全') : state === 'uncertain' ? '待确认' : state === 'danger' ? '严重' : state === 'warning' ? '预警' : '安全'),
    state,
    radarDown: Boolean(d.radarDown),
    alertId: text(d.alertId),
    live: Boolean(d.live),
    lateralOffset: num(d.lateralOffset),
    verticalClearance: num(d.verticalClearance),
    hookHeight: num(d.hookHeight),
    vehicleHeight: num(d.vehicleHeight),
    collinear: typeof d.collinear === 'boolean' ? d.collinear : undefined,
    ttcSeconds: num(d.ttcSeconds),
    mitigationCode: text(d.mitigationCode),
    mitigationLabel,
  }
}

export function mapOverviewMap(dto: unknown): OverviewMapDto {
  const d = (dto ?? {}) as OverviewMapDto
  return {
    baseDemo: Boolean(d.baseDemo),
    liveOverlay: Boolean(d.liveOverlay),
    simulatorEnabled: Boolean(d.simulatorEnabled),
    people: Array.isArray(d.people) ? d.people.map(mapPerson).filter(isMapPoint) : [],
    equipment: Array.isArray(d.equipment) ? d.equipment.map(mapEquipment).filter(isMapPoint) : [],
    fences: Array.isArray(d.fences) ? d.fences : [],
    collisionPairs: Array.isArray(d.collisionPairs)
      ? d.collisionPairs.map(mapCollisionPair).filter((item): item is MapCollisionPair => item !== null)
      : [],
  }
}

export function mapFeedItem(input: unknown): OverviewAlert {
  const d = (input ?? {}) as Record<string, unknown>
  const level = d.level === '紧急' ? '紧急' : d.level === '严重' ? '严重' : '一般'
  const timeline = Array.isArray(d.timeline)
    ? d.timeline.map((n) => {
        const node = (n ?? {}) as Record<string, unknown>
        return { time: String(node.time ?? ''), title: String(node.title ?? ''), detail: String(node.detail ?? '') }
      })
    : []
  return {
    id: String(d.id ?? ''),
    title: String(d.title ?? ''),
    level,
    summary: String(d.summary ?? ''),
    time: hhmmss(d.time),
    area: String(d.area ?? ''),
    objectName: String(d.objectName ?? ''),
    status: String(d.status ?? ''),
    timeline,
  }
}

export function mapFeed(dto: unknown): OverviewAlert[] {
  const d = (dto ?? {}) as { list?: unknown[] }
  return Array.isArray(d.list) ? d.list.map(mapFeedItem) : []
}

export function mapTrend(dto: unknown): OverviewTrendDto {
  const d = (dto ?? {}) as OverviewTrendDto
  return {
    demo: Boolean(d.demo),
    points: Array.isArray(d.points)
      ? d.points.map((p) => ({ label: String(p.label), total: Number(p.total), high: Number(p.high) }))
      : [],
  }
}

export function mapDistribution(dto: unknown): OverviewDistributionDto {
  const d = (dto ?? {}) as OverviewDistributionDto
  return {
    items: Array.isArray(d.items)
      ? d.items.map((i) => ({ type: String(i.type), count: Number(i.count) }))
      : [],
  }
}
