import { describe, expect, it } from 'vitest'
import { areaAnchorPoint, CAD_ZONES, resolveAreaCodes } from './siteAreaMatch'

describe('siteAreaMatch', () => {
  it('resolves legacy business area names and CAD area names to canonical CAD zone codes', () => {
    expect(resolveAreaCodes('装卸区 A')).toEqual(['AREA-WH-STEEL'])
    expect(resolveAreaCodes('龙门吊作业区')).toEqual(['AREA-RAIL-STEEL'])
    expect(resolveAreaCodes('翻箱机区')).toEqual(['AREA-TIP-ROOM'])
    expect(resolveAreaCodes('车辆通道')).toEqual(['AREA-ROAD-GATE'])
    expect(resolveAreaCodes('全部区域')).toHaveLength(CAD_ZONES.length)
    expect(resolveAreaCodes('自定义区域')).toEqual([])
  })

  it('produces deterministic non-overlapping schematic anchors inside a zone', () => {
    const a = areaAnchorPoint('AREA-WH-STEEL', 0, 4)
    const b = areaAnchorPoint('AREA-WH-STEEL', 1, 4)
    expect(a).not.toEqual(b)
    expect(a.x).toBeGreaterThan(15)
    expect(a.x).toBeLessThan(55)
    expect(a.y).toBeGreaterThan(35)
    expect(a.y).toBeLessThan(55)
  })
})
