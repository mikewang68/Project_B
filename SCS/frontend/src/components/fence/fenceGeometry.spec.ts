import { describe, expect, it } from 'vitest'
import { sitePlan } from '@/generated/sitePlan'
import { PLAN_RATIO } from '@/adapters/sitePlan'
import { fenceMetrics, offsetVertex, snapFencePoint } from './fenceGeometry'

const square = [{ x: 10, y: 10 }, { x: 11, y: 10 }, { x: 11, y: 11 }, { x: 10, y: 11 }]
const [left, top] = sitePlan.warehouse.rect
const corner = { x: left, y: top * PLAN_RATIO }
const rect = { width: 16 * 1330, height: 16 * 420 }

describe('CAD 围栏编辑', () => {
  it('uses CSS pixels at different scales and prioritizes corners over nearer edges', () => {
    const point = { x: left + 900 / rect.width, y: corner.y }
    expect(snapFencePoint(point, rect, 'auto')).toEqual({ kind: 'vertex', point: corner })
    expect(snapFencePoint(point, rect, 'edge')).toEqual({ kind: 'edge', point })
    expect(snapFencePoint(point, rect, 'free')).toBeNull()
    const farther = { x: left + 1100 / rect.width, y: corner.y }
    expect(snapFencePoint(farther, rect, 'vertex')).toBeNull()
    expect(snapFencePoint(farther, { width: 1330, height: 420 }, 'vertex')?.point).toEqual(corner)
    expect(snapFencePoint(corner, { width: 0, height: 0 }, 'auto')).toBeNull()
  })

  it('projects onto the warehouse edge in the selected mode', () => {
    const x = left + 0.3
    const snap = snapFencePoint({ x, y: corner.y - 0.05 }, rect, 'edge')
    expect(snap?.point).toEqual({ x: expect.closeTo(x, 7), y: expect.closeTo(corner.y, 7) })
  })

  it('converts east and north independently without mutating the input', () => {
    expect(offsetVertex(square, 0, -13.3, 4.2)?.[0]).toEqual({ x: 9, y: 9 })
    expect(square[0]).toEqual({ x: 10, y: 10 })
    expect(offsetVertex(square, 0, 0, 100)).toBeNull()
    expect(offsetVertex(square, 0, 13.3, 0)).toBeNull()
    expect(offsetVertex(square, 0, 26.6, -2.1)).toBeNull()
    expect(offsetVertex(square, 0, NaN, 0)).toBeNull()
    expect(offsetVertex(square, 9, 0, 0)).toBeNull()
  })

  it('includes the closing edge, regardless of winding, and rejects degenerate outlines', () => {
    for (const polygon of [square, [...square].reverse()]) {
      expect(fenceMetrics(polygon)?.area).toBeCloseTo(55.86)
      expect(fenceMetrics(polygon)?.perimeter).toBeCloseTo(35)
    }
    expect(fenceMetrics(square.slice(0, 2))).toBeNull()
    expect(fenceMetrics([...square, square[0]!])).toBeNull()
  })
})
