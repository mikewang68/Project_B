import type { AlertEvidence, AlertMapSource } from '@/types/alert'
import type { FenceRecord } from '@/types/fence'
import type { MapLocation, MapLocationContext } from '@/types/mapLocation'
import type { EquipmentPoint, PersonnelPoint } from '@/types/overview'
import { validFenceBoundary } from '@/components/fence/fenceBoundary'
import { fenceDistance, usablePosition } from './mapSafety'
import { isMapPoint } from './overview'

export interface AlertLocationInput extends AlertMapSource {
  id: string
  target: string
  evidence?: AlertEvidence | undefined
}

interface MapObjects {
  people: PersonnelPoint[]
  equipment: EquipmentPoint[]
  fences: FenceRecord[]
}

export const missingAlertLocation = '无可用告警坐标，也未匹配到地图对象编号。'

/** 仅拆分对象字段中的完整编号，保留连字符，避免把 G-CRANE-01 匹配到 CRANE-01。 */
function identifiers(text: string): string[] {
  if (typeof text !== 'string') return []
  return text.split(/[\s（）()、,，/]+/).filter(token => /^[\w.-]+$/.test(token) && /[\d_-]/.test(token))
}

function point({ x, y }: { x: number; y: number }) { return { x, y } }

function resolvedFence(alert: AlertLocationInput, targets: string[], personFence: string | undefined, map: MapObjects) {
  // 规则来源的去重键末段也可能是规则号，不当成围栏编号。
  const source = alert.decisionSourceType === 'FENCE' ? alert.decisionSourceCode || personFence : undefined
  const evidence = alert.evidence
  const ids = source ? [source] : [...targets, ...identifiers(evidence?.kind === 'personnel' ? evidence.fence : '')]
  const matches = map.fences.filter(f => ids.includes(f.id))
  const fence = matches[0]
  if (matches.length !== 1 || !fence || fence.status !== '已生效' || !Array.isArray(fence.polygon)
    || !fence.polygon.every(isMapPoint) || !validFenceBoundary(fence.polygon)) return undefined
  return fence
}

function otherPeople(people: PersonnelPoint[], related: PersonnelPoint[], fence: FenceRecord) {
  const relatedIds = new Set(related.map(person => person.id))
  const candidates = new Map<string, PersonnelPoint | null>()
  for (const person of people) {
    if (relatedIds.has(person.id) || !usablePosition(person)) continue
    // 同一个编号出现多个可用点位时，不能确定该人员现在是否在围栏内。
    candidates.set(person.id, candidates.has(person.id) ? null : person)
  }
  const nearby: PersonnelPoint[] = []
  for (const person of candidates.values()) {
    if (!person) continue
    const relation = fenceDistance(person, fence)?.relation
    if (relation && relation !== 'outside') nearby.push(person)
  }
  return nearby
}

function visibleEquipment(item: EquipmentPoint) {
  return item.state !== 'offline' && isMapPoint(item)
}

export function resolveAlertLocation(alert: AlertLocationInput, map: MapObjects, request: number): MapLocation | null {
  const key = `${alert.id}:${request}`
  const evidence = alert.evidence
  // 设备对和人员告警的去重键包含台账主键。target 可能仅含名称或工号。
  const pair = /^COLLISION:([^:]+):([^:]+)$/.exec(alert.dedupKey ?? '')
  const person = /^PERSON_(?:INTRUSION|BUFFER_WARNING):([^:]+):([^:]+)$/.exec(alert.dedupKey ?? '')
  const targets = identifiers(alert.target)
  const ids = new Set(pair ? pair.slice(1) : person ? [person[1]!] : targets)
  const people = pair ? [] : map.people.filter(p => ids.has(p.id) && usablePosition(p))
  const equipment = person ? [] : map.equipment.filter(e => ids.has(e.id) && visibleEquipment(e))
  const objects = [...people, ...equipment]
  const matched = new Set(objects.map(item => item.id))
  const ambiguous = matched.size !== objects.length
  const cameras = evidence?.kind === 'ai' && evidence.camera
    ? map.equipment.filter(e => e.id === evidence.camera && visibleEquipment(e)) : []
  const camera = cameras.length === 1 ? cameras[0] : undefined
  const fence = resolvedFence(alert, targets, person?.[2], map)

  // 历史证据不受当前对象缺失或编号冲突影响。只有可靠的当前关联进入独立图层。
  const context: MapLocationContext = {
    ...(fence && { fence }),
    people: ambiguous ? [] : people,
    equipment: ambiguous ? [] : equipment,
    nearby: fence ? otherPeople(map.people, people, fence) : [],
  }
  if (camera && !matched.has(camera.id)) context.equipment = [...context.equipment, camera]
  const base = fence || context.people.length || context.equipment.length ? { key, context } : { key }
  const track = evidence?.kind === 'personnel' ? evidence.track : undefined
  // 不能把破损的多点轨迹裁成一个看似准确的事件点。
  if (Array.isArray(track) && track.length && track.every(isMapPoint)) {
    return track.length === 1
      ? { ...base, kind: 'points', label: '告警记录点（约）', points: track.map(point) }
      : { ...base, kind: 'track', label: '告警记录轨迹·坐标版本待核对', points: track.map(point) }
  }

  if (ambiguous) return null
  if (objects.length) {
    const type = people.length && equipment.length ? '对象' : people.length ? '人员' : '设备'
    const partial = matched.size < ids.size ? '（部分匹配）' : ''
    return { ...base, kind: 'points', label: `${type}当前地图位置${partial} · ${[...matched].join('、')}`, points: objects.map(point) }
  }
  if (camera) return { ...base, kind: 'points', label: `摄像头当前地图位置 · ${camera.id}`, points: [point(camera)] }
  if (!fence) return null
  return { ...base, kind: 'area', label: `当前围栏范围 · ${fence.name || fence.id}`, points: fence.polygon.map(point) }
}
