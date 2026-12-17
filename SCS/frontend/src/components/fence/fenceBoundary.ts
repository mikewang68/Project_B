import type { FencePoint } from '@/types/fence'

function side(a: FencePoint, b: FencePoint, p: FencePoint): number {
  const cross = (b.x - a.x) * (p.y - a.y) - (b.y - a.y) * (p.x - a.x)
  return Math.abs(cross) < 1e-10 ? 0 : Math.sign(cross)
}

function separated(a: number, b: number, c: number, d: number): boolean {
  return Math.max(a, b) < Math.min(c, d) || Math.max(c, d) < Math.min(a, b)
}

function intersects(a: FencePoint, b: FencePoint, c: FencePoint, d: FencePoint): boolean {
  if (separated(a.x, b.x, c.x, d.x) || separated(a.y, b.y, c.y, d.y)) return false
  return side(a, b, c) * side(a, b, d) <= 0 && side(c, d, a) * side(c, d, b) <= 0
}

/** 接口按顶点顺序隐式闭合。相邻边共享端点，其他边相交或相触均不成简单多边形。 */
export function validFenceBoundary(points: FencePoint[]): boolean {
  const count = points.length
  if (count < 3) return false
  let hasCorner = false
  for (let i = 0; i < count; i++) {
    const a = points[i]!, b = points[(i + 1) % count]!
    if (!Number.isFinite(a.x) || !Number.isFinite(a.y) || a.x < 0 || a.x > 100 || a.y < 0 || a.y > 100) return false
    if (a.x === b.x && a.y === b.y) return false
    if (side(a, b, points[(i + 2) % count]!) !== 0) hasCorner = true
    for (let j = i + 2; j < count; j++) {
      if (i === 0 && j === count - 1) continue
      if (intersects(a, b, points[j]!, points[(j + 1) % count]!)) return false
    }
  }
  return hasCorner
}
