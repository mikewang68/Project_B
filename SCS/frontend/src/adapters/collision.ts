import type {
  CollisionEquipment,
  CollisionPair,
  CollisionRisk,
  CollisionSimulateResult,
  DistancePoint,
  LinkageStep,
  LinkageState,
} from '@/types/collision'

function finiteNumber(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isFinite(value) ? value : undefined
}

const RISK_FALLBACK: CollisionRisk = '安全'

export function mapDevice(dto: unknown): CollisionEquipment {
  const d = (dto ?? {}) as Partial<CollisionEquipment>
  return {
    id: d.id ?? '',
    name: d.name ?? '',
    type: d.type ?? '转运车辆',
    area: d.area ?? '',
    status: d.status ?? '',
    speed: finiteNumber(d.speed) ?? 0,
    direction: d.direction ?? '',
    controlStatus: d.controlStatus ?? '',
    communication: d.communication ?? '',
    radarStatus: d.radarStatus ?? '正常',
    lastUpdated: d.lastUpdated ?? '刚刚',
    risk: (d.risk ?? RISK_FALLBACK) as CollisionRisk,
    relatedEquipment: d.relatedEquipment ?? '',
    relatedEquipmentId: d.relatedEquipmentId,
    latestAlert: d.latestAlert ?? '',
    latestAlertId: d.latestAlertId ?? undefined,
    x: typeof d.x === 'number' ? d.x : undefined,
    y: typeof d.y === 'number' ? d.y : undefined,
  }
}

export function mapDeviceList(dto: unknown): CollisionEquipment[] {
  const d = (dto ?? {}) as { list?: unknown[] }
  return Array.isArray(d.list) ? d.list.map(mapDevice) : []
}

function mapSteps(raw: unknown): LinkageStep[] {
  if (!Array.isArray(raw)) return []
  return raw.map((s) => {
    const q = (s ?? {}) as { id: string; label: string; state: LinkageState; detail: string }
    return { id: q.id, label: q.label, state: q.state, detail: q.detail }
  })
}

export function mapPair(dto: unknown): CollisionPair {
  const d = (dto ?? {}) as Partial<CollisionPair>
  const risk = d.risk
  return {
    distance: finiteNumber(d.distance),
    relSpeed: finiteNumber(d.relSpeed),
    direction: typeof d.direction === 'string' && d.direction.trim() ? d.direction : undefined,
    radarQuality: finiteNumber(d.radarQuality),
    risk: risk === '安全' || risk === '预警' || risk === '严重' || risk === '紧急' ? risk : '待确认',
    radarDown: d.radarDown === true,
    ts: d.ts,
    alertId: d.alertId,
    pairId: d.pairId,
    steps: mapSteps(d.steps),
    lateralOffset: finiteNumber(d.lateralOffset),
    verticalClearance: finiteNumber(d.verticalClearance),
    hookHeight: finiteNumber(d.hookHeight),
    vehicleHeight: finiteNumber(d.vehicleHeight),
    collinear: typeof d.collinear === 'boolean' ? d.collinear : undefined,
    ttcSeconds: finiteNumber(d.ttcSeconds),
    mitigationCode: typeof d.mitigationCode === 'string' && d.mitigationCode.trim() ? d.mitigationCode.trim() : undefined,
    mitigationLabel: typeof d.mitigationLabel === 'string' && d.mitigationLabel.trim() ? d.mitigationLabel.trim() : undefined,
  }
}

export function mapTrend(dto: unknown): DistancePoint[] {
  const d = (dto ?? {}) as { points?: unknown[] }
  return Array.isArray(d.points)
    ? d.points.flatMap((p) => {
        const q = (p ?? {}) as DistancePoint
        const value = finiteNumber(q.value)
        return value === undefined ? [] : [{ label: q.label ?? '', value }]
      })
    : []
}

export function mapSimulate(dto: unknown): CollisionSimulateResult {
  const d = (dto ?? {}) as Partial<CollisionSimulateResult>
  const pair = mapPair(dto)
  return {
    ...pair,
    deviceStopped: !!d.deviceStopped,
    controlFailure: !!d.controlFailure,
    plcStatus: d.plcStatus ?? '待命',
    device: mapDevice(d.device),
    related: mapDevice(d.related),
  }
}

export function mapStepsResponse(dto: unknown): LinkageStep[] {
  const d = (dto ?? {}) as { steps?: unknown }
  return mapSteps(d.steps)
}
