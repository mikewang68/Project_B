import { isMapPoint } from '@/adapters/overview'
import { validFenceBoundary } from '@/components/fence/fenceBoundary'
import type { FencePoint, FenceRecord } from '@/types/fence'
import type { TrackPoint } from '@/types/personnel'

export interface TrackCrossing {
  fenceId: string
  name: string
  action: '进入' | '离开'
  frame: number
}

export interface TrackFrame {
  point: FencePoint & { breakBefore?: boolean }
  /** 原轨迹上已到达的最后一个采样点，交点不计入采样数。 */
  sample: number
  label: string
  time: string
}

export interface TrackReview {
  frames: TrackFrame[]
  events: TrackCrossing[]
  fenceCount: number
}

interface Crossing extends Omit<TrackCrossing, 'frame'> {
  position: number
}

// 接口百分比到 CAD 平面为仿射变换，交点在线段上的比例和内外关系保持不变。
const EPS = 1e-9

function interpolate(a: FencePoint, b: FencePoint, t: number): FencePoint {
  return { x: a.x + (b.x - a.x) * t, y: a.y + (b.y - a.y) * t }
}

/** 顶点可能命中两条边。共线时按重叠段的两端切分，边界本身不算内外。 */
function splitSegment(a: FencePoint, b: FencePoint, polygon: FencePoint[]): number[] {
  const dx = b.x - a.x, dy = b.y - a.y
  const length = Math.hypot(dx, dy)
  if (length < EPS) return []
  const cuts = [0, 1]
  function add(t: number) {
    if (t > EPS && t < 1 - EPS) cuts.push(t)
  }
  for (let i = 0; i < polygon.length; i++) {
    const p = polygon[i]!, q = polygon[(i + 1) % polygon.length]!
    const ex = q.x - p.x, ey = q.y - p.y
    const px = p.x - a.x, py = p.y - a.y
    const det = dx * ey - dy * ex
    const cross = px * dy - py * dx
    if (Math.abs(det) <= EPS * length) {
      if (Math.abs(cross) <= EPS * length) {
        add((px * dx + py * dy) / (length * length))
        add(((px + ex) * dx + (py + ey) * dy) / (length * length))
      }
    } else {
      const u = cross / det
      if (u >= -EPS && u <= 1 + EPS) add((px * ey - py * ex) / det)
    }
  }
  cuts.sort((x, y) => x - y)
  return cuts.filter((t, i) => !i || t - cuts[i - 1]! > EPS)
}

function strictlyInside(point: FencePoint, polygon: FencePoint[]): boolean | undefined {
  let inside = false
  for (let i = 0; i < polygon.length; i++) {
    const a = polygon[i]!, b = polygon[(i + 1) % polygon.length]!
    const dx = b.x - a.x, dy = b.y - a.y
    const cross = dx * (point.y - a.y) - dy * (point.x - a.x)
    if (Math.abs(cross) <= EPS * Math.hypot(dx, dy)
      && point.x >= Math.min(a.x, b.x) - EPS && point.x <= Math.max(a.x, b.x) + EPS
      && point.y >= Math.min(a.y, b.y) - EPS && point.y <= Math.max(a.y, b.y) + EPS) return undefined
    if ((a.y > point.y) !== (b.y > point.y)) {
      const intersectionX = a.x + (point.y - a.y) * dx / dy
      if (point.x < intersectionX) inside = !inside
    }
  }
  return inside
}

function crossings(points: TrackPoint[], fence: FenceRecord): Crossing[] {
  const results: Crossing[] = []
  let previous: boolean | undefined
  for (let i = 0; i + 1 < points.length; i++) {
    const a = points[i]!, b = points[i + 1]!
    if (b.breakBefore) {
      previous = undefined
      continue
    }
    const cuts = splitSegment(a, b, fence.polygon)
    for (let j = 1; j < cuts.length; j++) {
      const start = cuts[j - 1]!
      const inside = strictlyInside(interpolate(a, b, (start + cuts[j]!) / 2), fence.polygon)
      // 沿边行走、停在边界或折返都先保留上一次明确状态，离开边界后再判定。
      if (inside === undefined) continue
      if (previous !== undefined && previous !== inside) {
        results.push({ position: i + start, fenceId: fence.id, name: fence.name || fence.id, action: inside ? '进入' : '离开' })
      }
      previous = inside
    }
  }
  return results
}

/** 只展示服务端提供的北京时间。没有日期，不能由时分推断跨天、时长或交点时刻。 */
function clock(value: string): string {
  return typeof value === 'string' && /^(?:[01]\d|2[0-3]):[0-5]\d(?::[0-5]\d)?$/.test(value) ? value : ''
}

export function buildTrackReview(points: TrackPoint[], fences: FenceRecord[]): TrackReview {
  const frames: TrackFrame[] = [], events: TrackCrossing[] = []
  const active = fences.filter(f => f.status === '已生效' && Array.isArray(f.polygon)
    && f.polygon.every(isMapPoint) && validFenceBoundary(f.polygon))
  const ordered = active.flatMap(f => crossings(points, f)).sort((a, b) => a.position - b.position)
  let next = 0
  for (const [sample, point] of points.entries()) {
    const time = clock(point.time)
    frames.push({ sample, point, label: `采样 ${sample + 1}/${points.length}`, time: time || '时间未知' })
    // 同一处命中多个围栏只插入一帧。原轨迹和采样序号始终不变。
    let position = sample
    while (next < ordered.length && ordered[next]!.position < sample + 1) {
      const event = ordered[next++]!
      if (event.position - position > EPS) {
        position = event.position
        const end = points[sample + 1]!
        const endTime = clock(end.time)
        frames.push({
          sample, point: interpolate(point, end, position - sample), label: `采样 ${sample + 1} → ${sample + 2}`,
          time: time && endTime ? `${time} → ${endTime}` : '时间未知',
        })
      }
      events.push({ frame: frames.length - 1, fenceId: event.fenceId, name: event.name, action: event.action })
    }
  }
  return { frames, events, fenceCount: active.length }
}
