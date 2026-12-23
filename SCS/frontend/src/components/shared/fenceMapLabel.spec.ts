import { describe, expect, it } from 'vitest'
import type { FencePoint, FenceRecord } from '@/types/fence'
import { fenceLabelAnchor, fenceMapLabel } from './fenceMapLabel'

type Fence = Pick<FenceRecord, 'id' | 'name' | 'polygon'>

function fence(id: string, polygon: FencePoint[]): Fence {
  return { id, name: '围栏全称', polygon }
}

function box(left: number, top: number, right: number, bottom: number): FencePoint[] {
  return [{ x: left, y: top }, { x: right, y: top }, { x: right, y: bottom }, { x: left, y: bottom }]
}

describe('fenceLabelAnchor', () => {
  it('puts the name just below the outline, starting at its left edge', () => {
    const anchor = fenceLabelAnchor(fence('FENCE-REBAR-HANDOVER', box(40, 50, 50, 60)))
    expect(anchor?.side).toBe('below')
    expect(anchor?.align).toBe('start')
    expect(anchor?.x).toBeCloseTo(40.25, 8)
    // 换成等比视图再换回平面图高度的百分比，下沿还是最大的 y 百分比
    expect(anchor?.y).toBeCloseTo(60, 8)
  })

  it('right-aligns a fence in the east so the name cannot run off the plan', () => {
    const anchor = fenceLabelAnchor(fence('FENCE-X', box(90, 20, 96, 60)))
    expect(anchor?.align).toBe('end')
    expect(anchor?.x).toBeCloseTo(96, 8)
  })

  it('moves the two crowded fences to the side named in the table', () => {
    const silo = fenceLabelAnchor(fence('FENCE-SILO-LOADING', box(34, 75, 38, 82)))
    expect(silo?.side).toBe('above')
    expect(silo?.y).toBeCloseTo(75, 8)
    const gate = fenceLabelAnchor(fence('FENCE-EAST-GATE', box(90, 60, 96, 78)))
    expect(gate?.side).toBe('left')
    expect(gate?.align).toBe('end')
    expect(gate?.x).toBeCloseTo(90, 8)
    // 压在外接框偏上的一侧，避开下面的停车场
    expect(gate?.y).toBeCloseTo(60 + (78 - 60) * 0.25, 8)
  })

  it('draws no name until three points close the outline', () => {
    expect(fenceLabelAnchor(fence('FENCE-X', box(40, 50, 50, 60).slice(0, 2)))).toBeNull()
  })
})

describe('fenceMapLabel', () => {
  it('uses the short name for seeded fences and the full name for any other', () => {
    const outline = box(40, 50, 50, 60)
    expect(fenceMapLabel(fence('FENCE-TIPPER-ZONE', outline))).toBe('1# 翻箱')
    expect(fenceMapLabel(fence('FENCE-TIPPER-02', outline))).toBe('2# 翻箱')
    expect(fenceMapLabel(fence('FENCE-REBAR-CRANE-ZONE', outline))).toBe('钢材门吊跨区')
    expect(fenceMapLabel(fence('FENCE-999', outline))).toBe('围栏全称')
  })

  it('staggers adjacent silo and tipper fence labels to avoid collisions', () => {
    const flyAsh = fenceLabelAnchor(fence('FENCE-FLY-ASH-SILO', box(38, 75, 55, 82)))
    expect(flyAsh?.side).toBe('above')
    expect(flyAsh?.align).toBe('end')
    const tip2 = fenceLabelAnchor(fence('FENCE-TIPPER-02', box(41, 85, 43, 88)))
    expect(tip2?.side).toBe('above')
  })
})
