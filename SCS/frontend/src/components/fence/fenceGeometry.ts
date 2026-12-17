import { PLAN_METRES_PER_UNIT, PLAN_RATIO } from '@/adapters/sitePlan'
import { sitePlan } from '@/generated/sitePlan'
import type { PlanPoint, PlanRect } from '@/types/sitePlan'
import type { FencePoint } from '@/types/fence'
import { validFenceBoundary } from './fenceBoundary'

export type SnapMode = 'free' | 'vertex' | 'edge' | 'auto'
export interface SnapResult { kind: 'vertex' | 'edge'; point: FencePoint }
export const SNAP_RADIUS_PX = 10

// 视图高度只保留三位小数，实际距离取站场窗口的米制跨度。
const mx = PLAN_METRES_PER_UNIT
const my = (sitePlan.window.y_max - sitePlan.window.y_min) / 100

function buildCadGeometry() {
  const vertices: FencePoint[] = []
  const segments: { start: FencePoint; dx: number; dy: number; lengthSquared: number }[] = []
  function path(points: PlanPoint[], closed = false) {
    const line = points.map(([x, y]) => ({ x, y: y * PLAN_RATIO }))
    vertices.push(...line)
    for (let i = 0; i < line.length - (closed ? 0 : 1); i++) {
      const start = line[i]!, end = line[(i + 1) % line.length]!
      const dx = (end.x - start.x) * mx, dy = (end.y - start.y) * my
      const lengthSquared = dx * dx + dy * dy
      if (lengthSquared > 0) segments.push({ start, dx, dy, lengthSquared })
    }
  }
  function rect([left, top, right, bottom]: PlanRect) {
    path([[left, top], [right, top], [right, bottom], [left, bottom]], true)
  }
  path(sitePlan.shell, true)
  for (const item of [...sitePlan.buildings, ...sitePlan.annexes, ...sitePlan.weighbridges]) path(item.polygon, true)
  for (const belt of sitePlan.greenbelts) path(belt, true)
  const { warehouse } = sitePlan
  rect(warehouse.rect)
  for (const x of warehouse.bayLines) path([[x, warehouse.rect[1]], [x, warehouse.rect[3]]])
  for (const module of sitePlan.siloModules) rect(module.rect)
  for (const room of sitePlan.tipperRooms) {
    rect(room.rect)
    rect(room.rail)
  }
  for (const item of [...sitePlan.roads, ...sitePlan.rails, ...sitePlan.gantries]) path(item.points)
  for (const curb of sitePlan.curbs) path(curb)
  for (const runway of sitePlan.craneRunways) for (const line of runway.lines) path(line)
  return { vertices, segments }
}

let geometry: ReturnType<typeof buildCadGeometry> | undefined

/** 先做米制垂足投影，再按当前视口的 CSS 像素判定是否命中。自动模式优先捕捉角点。 */
export function snapFencePoint(
  point: FencePoint,
  rect: Pick<DOMRect, 'width' | 'height'>,
  mode: SnapMode,
  thresholdPx = SNAP_RADIUS_PX,
): SnapResult | null {
  if (mode === 'free' || !(rect.width > 0 && rect.height > 0) || !inWindow(point)) return null
  const { vertices, segments } = geometry ??= buildCadGeometry()
  let best: SnapResult | null = null
  let limit = Math.max(0, thresholdPx) ** 2
  function consider(x: number, y: number, kind: SnapResult['kind']) {
    const distance = ((x - point.x) * rect.width / 100) ** 2 + ((y - point.y) * rect.height / 100) ** 2
    if (distance <= limit && x >= 0 && x <= 100 && y >= 0 && y <= 100) {
      best = { kind, point: { x, y } }
      limit = distance
    }
  }
  if (mode !== 'edge') {
    for (const p of vertices) consider(p.x, p.y, 'vertex')
    if (best || mode === 'vertex') return best
  }
  for (const { start, dx, dy, lengthSquared } of segments) {
    const dot = (point.x - start.x) * mx * dx + (point.y - start.y) * my * dy
    const t = Math.max(0, Math.min(1, dot / lengthSquared))
    consider(start.x + t * dx / mx, start.y + t * dy / my, 'edge')
  }
  return best
}

function inWindow({ x, y }: FencePoint) {
  return x >= 0 && x <= 100 && y >= 0 && y <= 100
}

/** 东、北为正。两轴作为一次操作，越界时整次拒绝，避免把精调截断到图边。 */
export function offsetVertex(points: FencePoint[], index: number, east: number, north: number): FencePoint[] | null {
  const from = points[index]
  if (!from || !Number.isFinite(east) || !Number.isFinite(north)) return null
  const point = { x: from.x + east / mx, y: from.y - north / my }
  if (!inWindow(point)) return null
  const next = points.map((p, i) => i === index ? point : p)
  return next.length >= 3 && !validFenceBoundary(next) ? null : next
}

/** 只显示有效闭合轮廓的读数，平移到首点附近再求面积，减小小围栏的舍入误差。 */
export function fenceMetrics(points: FencePoint[]) {
  if (!validFenceBoundary(points)) return null
  const origin = points[0]!
  let twiceArea = 0, perimeter = 0
  for (let i = 0; i < points.length; i++) {
    const a = points[i]!, b = points[(i + 1) % points.length]!
    twiceArea += (a.x - origin.x) * (b.y - origin.y) - (a.y - origin.y) * (b.x - origin.x)
    perimeter += Math.hypot((b.x - a.x) * mx, (b.y - a.y) * my)
  }
  return { area: Math.abs(twiceArea) * mx * my / 2, perimeter }
}
