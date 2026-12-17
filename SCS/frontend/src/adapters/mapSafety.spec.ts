import { describe, expect, it } from 'vitest'
import { mapAreas } from './mapSearch'
import { areaPresence, fenceDistance, nearestHazard, usablePosition } from './mapSafety'
import type { FenceRecord } from '@/types/fence'
import type { PersonnelPoint } from '@/types/overview'

const square = [
  { x: 40, y: 40 },
  { x: 60, y: 40 },
  { x: 60, y: 60 },
  { x: 40, y: 60 },
]

function fence(overrides: Partial<FenceRecord> = {}): FenceRecord {
  return {
    id: 'FENCE-001',
    name: '危险围栏',
    kind: '危险区域',
    tone: 'danger',
    area: '测试区域',
    version: 'v1.0',
    status: '已生效',
    effectiveAt: '',
    expiresAt: '',
    teams: '',
    approver: '',
    edgeSynced: 4,
    edgeTotal: 4,
    polygon: square,
    bufferDistance: 5,
    nodes: [],
    ...overrides,
  }
}

function person(overrides: Partial<PersonnelPoint> = {}): PersonnelPoint {
  return {
    id: 'P-001',
    name: '人员',
    team: '作业班组',
    status: '在线',
    battery: 80,
    area: '',
    risk: '正常',
    state: 'normal',
    x: 0,
    y: 0,
    positioningQuality: '良好',
    braceletStatus: '在线',
    positionSource: 'live',
    ...overrides,
  }
}

describe('nearestHazard', () => {
  it('uses CAD metre scales for segment projection and buffer relation', () => {
    const result = nearestHazard({ x: 61, y: 50 }, [fence({ bufferDistance: 14 })])

    expect(result?.nearest).toEqual({ x: 60, y: 50 })
    expect(result?.metres).toBeCloseTo(13.3, 8)
    expect(result?.relation).toBe('buffer')

    const verticalResult = nearestHazard({ x: 50, y: 61 }, [fence({ bufferDistance: 5 })])
    expect(verticalResult?.nearest).toEqual({ x: 50, y: 60 })
    expect(verticalResult?.metres).toBeCloseTo(4.2, 8)
    expect(verticalResult?.relation).toBe('buffer')
  })

  it('distinguishes boundary from inside and keeps core relations ahead of buffer', () => {
    const boundary = nearestHazard({ x: 40, y: 50 }, [fence()])
    expect(boundary?.relation).toBe('boundary')
    expect(boundary?.metres).toBe(0)

    const inside = nearestHazard({ x: 50, y: 50 }, [fence()])
    expect(inside?.relation).toBe('inside')
    expect(inside?.metres).toBe(42)

    const farBuffer = fence({ id: 'FENCE-BUFFER', polygon: [
      { x: 10, y: 45 }, { x: 12, y: 45 }, { x: 12, y: 55 }, { x: 10, y: 55 },
    ], bufferDistance: 20 })
    const core = fence({ id: 'FENCE-CORE' })
    expect(nearestHazard({ x: 40, y: 50 }, [farBuffer, core])?.fence.id).toBe('FENCE-CORE')
  })

  it('returns the nearest eligible fence outside all hazard boundaries', () => {
    const result = nearestHazard({ x: 80, y: 50 }, [fence()])

    expect(result?.fence.id).toBe('FENCE-001')
    expect(result?.nearest).toEqual({ x: 60, y: 50 })
    expect(result?.metres).toBe(266)
    expect(result?.relation).toBe('outside')
  })

  it('rejects ineffective, non-dangerous, authorized and self-intersecting fences', () => {
    const invalidShape = [
      { x: 40, y: 40 }, { x: 60, y: 60 }, { x: 40, y: 60 }, { x: 60, y: 40 },
    ]
    const fences = [
      fence({ id: 'DRAFT', status: '草稿' }),
      fence({ id: 'DISABLED', status: '已停用' }),
      fence({ id: 'NORMAL', kind: '设备区域', tone: 'normal' }),
      fence({ id: 'AUTHORIZED', kind: '授权区域', tone: 'danger' }),
      fence({ id: 'SELF-CROSSING', polygon: invalidShape }),
    ]

    expect(nearestHazard({ x: 50, y: 50 }, fences)).toBeUndefined()
  })

  it('exposes single-fence distance for any effective fence kind', () => {
    const normal = fence({ kind: '设备区域', tone: 'normal' })
    const result = fenceDistance({ x: 50, y: 50 }, normal)
    expect(result).toMatchObject({ fence: normal, relation: 'inside' })
    expect(result?.metres).toBeCloseTo(42, 8)
    expect(fenceDistance({ x: 50, y: 50 }, fence({ status: '草稿' }))).toBeUndefined()
  })
})

const usablePositionCases: Array<[string, Partial<PersonnelPoint>, boolean]> = [
  ['valid live position', {}, true],
  ['ledger snapshot position', { positionSource: 'snapshot' }, true],
  ['empty ID', { id: '  ' }, false],
  ['invalid coordinate', { x: Number.NaN }, false],
  ['offline person', { status: '离线' }, false],
  ['offline marker', { state: 'offline' }, false],
  ['no signal', { positioningQuality: '无信号' }, false],
  ['invalid position quality', { positioningQuality: '无效' }, false],
  ['offline bracelet', { braceletStatus: '离线' }, false],
  ['expired source', { positionSource: 'expired' }, false],
  ['unknown source', { positionSource: 'unknown' }, false],
]

describe('usablePosition', () => {
  it.each(usablePositionCases)('%s', (_label, overrides, expected) => {
    expect(usablePosition(person(overrides))).toBe(expected)
  })
})

describe('usablePosition', () => {
  it('rejects a legacy point without a position source', () => {
    const legacy = person()
    delete legacy.positionSource
    expect(usablePosition(legacy)).toBe(false)
  })
})

describe('areaPresence', () => {
  it('uses all eight CAD areas, assigns shared boundaries deterministically, and counts outside', () => {
    const steel = mapAreas[0]!
    const warehouse = mapAreas[1]!
    const sharedBoundary = { x: 30, y: 51.467 }
    const result = areaPresence([
      person({ id: 'P-STEEL', x: 30, y: 56 }),
      person({ id: 'P-WAREHOUSE', x: 30, y: 44 }),
      person({ id: 'P-DUPLICATE', x: 30, y: 56 }),
      person({ id: 'P-DUPLICATE', x: 30, y: 44 }),
      person({ id: 'P-BOUNDARY', x: sharedBoundary.x, y: sharedBoundary.y }),
      person({ id: 'P-SNAPSHOT', x: 0, y: 0, positionSource: 'snapshot' }),
      person({ id: 'P-UNKNOWN', x: 30, y: 56, positionSource: 'unknown' }),
      person({ id: 'P-OFFLINE', x: 30, y: 56, status: '离线' }),
    ])

    expect(result.areas).toHaveLength(8)
    expect(new Set(result.areas.map(entry => entry.area.id)).size).toBe(8)
    expect(result.areas.find(entry => entry.area.id === steel.id)?.people.map(p => p.id)).toEqual([
      'P-STEEL', 'P-DUPLICATE', 'P-BOUNDARY',
    ])
    expect(result.areas.find(entry => entry.area.id === warehouse.id)?.people.map(p => p.id)).toEqual(['P-WAREHOUSE'])
    expect(result.outside.map(p => p.id)).toEqual(['P-SNAPSHOT'])
    expect(result.total).toBe(5)
    expect(result.excluded).toBe(2)
  })

  it('keeps separate CAD parts within one area as one area entry', () => {
    const area = mapAreas.find(entry => entry.parts && entry.parts.length > 1)!
    const part = area.parts![0]!
    const point = {
      x: (part[0]!.x + part[2]!.x) / 2,
      y: (part[0]!.y + part[2]!.y) / 2,
    }
    const result = areaPresence([person({ id: 'P-PART', ...point })])

    expect(result.areas.filter(entry => entry.area.id === area.id)[0]?.people.map(p => p.id)).toEqual(['P-PART'])
    expect(result.total).toBe(1)
    expect(result.outside).toEqual([])
  })
})
