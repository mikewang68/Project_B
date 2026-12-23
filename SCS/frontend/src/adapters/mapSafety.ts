import type { MapTarget } from './mapSearch'
import { mapAreas } from './mapSearch'
import { validFenceBoundary } from '@/components/fence/fenceBoundary'
import { sitePlan } from '@/generated/sitePlan'
import type { FencePoint, FenceRecord } from '@/types/fence'
import type { PersonnelPoint } from '@/types/overview'
import { isMapPoint } from './overview'

export type HazardRelation = 'inside' | 'boundary' | 'buffer' | 'outside'

export interface HazardDistance {
  fence: FenceRecord
  nearest: FencePoint
  metres: number
  relation: HazardRelation
}

export interface AreaPresence {
  areas: Array<{ area: MapTarget; people: PersonnelPoint[] }>
  outside: PersonnelPoint[]
  excluded: number
  total: number
}

type CadPoint = { x: number; y: number }

type BoundaryProjection = {
  nearest: FencePoint
  metres: number
}

const BOUNDARY_EPSILON = 1e-6

const { window: cadWindow } = sitePlan
const metresPerPercentX = (cadWindow.x_max - cadWindow.x_min) / 100
const metresPerPercentY = (cadWindow.y_max - cadWindow.y_min) / 100

function toCad(point: FencePoint): CadPoint {
  return {
    x: cadWindow.x_min + point.x * metresPerPercentX,
    y: cadWindow.y_max - point.y * metresPerPercentY,
  }
}

function fromCad(point: CadPoint): FencePoint {
  return {
    x: (point.x - cadWindow.x_min) / metresPerPercentX,
    y: (cadWindow.y_max - point.y) / metresPerPercentY,
  }
}

function isFencePoint(value: unknown): value is FencePoint {
  return isMapPoint(value)
}

function pointOnSegment(point: FencePoint, start: FencePoint, end: FencePoint): boolean {
  const dx = end.x - start.x
  const dy = end.y - start.y
  const cross = (point.x - start.x) * dy - (point.y - start.y) * dx
  if (Math.abs(cross) > BOUNDARY_EPSILON) return false
  return point.x >= Math.min(start.x, end.x) - BOUNDARY_EPSILON
    && point.x <= Math.max(start.x, end.x) + BOUNDARY_EPSILON
    && point.y >= Math.min(start.y, end.y) - BOUNDARY_EPSILON
    && point.y <= Math.max(start.y, end.y) + BOUNDARY_EPSILON
}

/** 偶奇规则射线法，边界点单独保留为 boundary。 */
function pointInPolygon(point: FencePoint, polygon: FencePoint[]): { inside: boolean; boundary: boolean } {
  let inside = false
  const count = polygon.length
  for (let i = 0, j = count - 1; i < count; j = i++) {
    const start = polygon[j]!
    const end = polygon[i]!
    if (pointOnSegment(point, start, end)) return { inside: true, boundary: true }
    const crosses = (start.y > point.y) !== (end.y > point.y)
    if (crosses && point.x < (end.x - start.x) * (point.y - start.y) / (end.y - start.y) + start.x) {
      inside = !inside
    }
  }
  return { inside, boundary: false }
}

function projectToSegment(point: FencePoint, start: FencePoint, end: FencePoint): BoundaryProjection {
  const p = toCad(point)
  const a = toCad(start)
  const b = toCad(end)
  const dx = b.x - a.x
  const dy = b.y - a.y
  const lengthSquared = dx * dx + dy * dy
  const t = lengthSquared === 0
    ? 0
    : Math.max(0, Math.min(1, ((p.x - a.x) * dx + (p.y - a.y) * dy) / lengthSquared))
  const projected = { x: a.x + t * dx, y: a.y + t * dy }
  return {
    nearest: fromCad(projected),
    metres: Math.hypot(p.x - projected.x, p.y - projected.y),
  }
}

function nearestBoundary(point: FencePoint, polygon: FencePoint[]): BoundaryProjection {
  let nearest: BoundaryProjection | undefined
  for (let i = 0, j = polygon.length - 1; i < polygon.length; j = i++) {
    const projection = projectToSegment(point, polygon[j]!, polygon[i]!)
    if (!nearest || projection.metres < nearest.metres) nearest = projection
  }
  return nearest ?? { nearest: point, metres: Number.POSITIVE_INFINITY }
}

function validFenceForDistance(fence: FenceRecord): boolean {
  return fence.status === '已生效'
    && Array.isArray(fence.polygon)
    && validFenceBoundary(fence.polygon)
}

function eligibleHazard(fence: FenceRecord): boolean {
  return fence.kind !== '授权区域'
    && (fence.kind === '危险区域' || fence.tone === 'danger')
}

function relationFor(point: FencePoint, fence: FenceRecord, projection: BoundaryProjection): HazardRelation {
  const location = pointInPolygon(point, fence.polygon)
  if (location.boundary) return 'boundary'
  if (location.inside) return 'inside'
  const bufferDistance = typeof fence.bufferDistance === 'number' && Number.isFinite(fence.bufferDistance)
    ? Math.max(0, fence.bufferDistance)
    : 0
  return projection.metres <= bufferDistance + BOUNDARY_EPSILON ? 'buffer' : 'outside'
}

function relationPriority(relation: HazardRelation): number {
  return relation === 'outside' ? 2 : relation === 'buffer' ? 1 : 0
}

/** 计算单个已生效、边界有效围栏的距离，不限制围栏危险等级。 */
export function fenceDistance(person: FencePoint, fence: FenceRecord): HazardDistance | undefined {
  if (!isFencePoint(person) || !fence || !validFenceForDistance(fence)) return undefined
  const projection = nearestBoundary(person, fence.polygon)
  return {
    fence,
    nearest: projection.nearest,
    metres: projection.metres,
    relation: relationFor(person, fence, projection),
  }
}

/** 取当前人员相对于可用危险围栏的最近边界点和空间关系。 */
export function nearestHazard(person: FencePoint, fences: FenceRecord[]): HazardDistance | undefined {
  if (!isFencePoint(person) || !Array.isArray(fences)) return undefined

  let selected: HazardDistance | undefined
  for (const fence of fences) {
    if (!fence || !eligibleHazard(fence)) continue
    const result = fenceDistance(person, fence)
    if (!result) continue
    const priority = relationPriority(result.relation)
    if (!selected || priority < relationPriority(selected.relation)
      || (priority === relationPriority(selected.relation) && result.metres < selected.metres)) {
      selected = result
    }
  }
  return selected
}

function normalized(value: unknown): string {
  return typeof value === 'string' ? value.trim().toLowerCase() : ''
}

function unavailableLabel(value: unknown): boolean {
  return ['离线', '无信号', '无效', 'offline', 'invalid', 'no signal', 'no-signal', 'no_signal'].includes(normalized(value))
}

/** 只有在线、坐标有效且定位来源仍可用于地图统计的人员才参与空间计算。 */
export function usablePosition(person: PersonnelPoint): boolean {
  if (!person || typeof person !== 'object') return false
  if (typeof person.id !== 'string' || !person.id.trim() || !isFencePoint(person)) return false
  if (person.status !== '在线' || person.state === 'offline') return false
  if (unavailableLabel(person.positioningQuality) || unavailableLabel(person.braceletStatus)) return false
  return person.positionSource === 'live' || person.positionSource === 'snapshot'
}

function uniqueAreas(): MapTarget[] {
  const seen = new Set<string>()
  return mapAreas.filter((area) => {
    if (seen.has(area.id)) return false
    seen.add(area.id)
    return true
  })
}

function areaContains(point: FencePoint, area: MapTarget): boolean {
  const parts = area.parts?.length ? area.parts : [area.points]
  return parts.some((part) => part.length >= 3 && part.every(isFencePoint) && pointInPolygon(point, part).inside)
}

/** 按 CAD 八个分区顺序查找坐标所属分区编号；区外或坐标无效返回空字符串。 */
export function findAreaCode(point: FencePoint | null | undefined): string {
  if (!isFencePoint(point)) return ''
  for (const area of uniqueAreas()) {
    if (areaContains(point, area)) return area.id
  }
  return ''
}

/** 按 CAD 八个独立分区统计人员，边界按 mapAreas 顺序确定归属。 */
export function areaPresence(people: PersonnelPoint[]): AreaPresence {
  const areas = uniqueAreas().map(area => ({ area, people: [] as PersonnelPoint[] }))
  const outside: PersonnelPoint[] = []
  const countedIds = new Set<string>()
  let excluded = 0
  let total = 0

  for (const person of people) {
    if (!usablePosition(person)) {
      excluded += 1
      continue
    }
    const id = person.id.trim()
    if (countedIds.has(id)) continue
    countedIds.add(id)
    total += 1
    let matched = false
    for (const entry of areas) {
      if (!areaContains(person, entry.area)) continue
      entry.people.push(person)
      matched = true
      break
    }
    if (!matched) outside.push(person)
  }

  return { areas, outside, excluded, total }
}
