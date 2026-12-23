import { describe, expect, it } from 'vitest'
import { mapAlertPage } from './alert'
import { resolveAlertLocation, type AlertLocationInput } from './alertLocation'
import { mapAlertToMobileIncident } from './mobileAlert'
import { mapFences, mapOverviewMap, mapPerson } from './overview'
import type { FenceRecord } from '@/types/fence'

const polygon = [{ x: 10, y: 10 }, { x: 20, y: 10 }, { x: 20, y: 20 }]
const map = mapOverviewMap({
  people: [
    { id: 'P-1003', name: '赵磊', area: '装卸区 A', x: 42, y: 58, status: '在线', positionSource: 'snapshot' },
    { id: 'P-1004', status: '离线', x: 24, y: 42, positionSource: 'snapshot' },
    { id: 'P-1005', x: null, y: 42, status: '在线', positionSource: 'snapshot' },
  ],
  equipment: [
    { id: 'CRANE-01', name: 'G-CRANE-01', x: 60, y: 40 }, { id: 'VEH-08', x: 30, y: 20 },
    { id: 'CAM-01', x: 0, y: 100 }, { id: 'VEH-09', x: 70 },
  ],
  fences: [
    { id: 'F-01', name: '吊装作业禁入区', status: '已生效', kind: '危险区域', tone: 'danger', polygon },
    { id: 'F-02', status: '已生效', polygon: [...polygon, { x: null, y: 30 }] },
  ],
})
const context = { ...map, fences: mapFences(map) }
const alert = { id: 'ALM-1', target: '赵磊（P-1003）' }
const personnel = { kind: 'personnel', currentPosition: '', fence: '', band: '', bandState: '', heartRate: '' } as const
function locate(input: Partial<AlertLocationInput>, request = 1) {
  return resolveAlertLocation({ ...alert, ...input }, context, request)
}

describe('告警定位', () => {
  it('优先使用记录点，轨迹保留原顺序并提示版本待核对', () => {
    const track = [{ x: 0, y: 100 }]
    expect(locate({ evidence: { ...personnel, track } })).toMatchObject({ kind: 'points', label: '告警记录点（约）', points: track })
    expect(locate({ evidence: { ...personnel, track: polygon } })).toMatchObject({ kind: 'track', label: '告警记录轨迹·坐标版本待核对', points: polygon })
  })

  it('损坏的轨迹不会裁成假单点，重复主动定位更换 key', () => {
    const input = { evidence: { ...personnel, track: [{ x: 0, y: 100 }, { x: 101, y: 1 }] } }
    expect(locate(input)?.points).toEqual([{ x: 42, y: 58 }])
    expect(locate(input)?.label).toContain('人员当前地图位置')
    expect(locate(input)?.key).not.toBe(locate(input, 2)?.key)
  })

  it('大屏列表的去重键保留两个设备主键，不能根据名称或后缀补造点位', () => {
    const page = mapAlertPage({ list: [{ ...alert, target: '龙门吊 / 转运车', dedupKey: 'COLLISION:VEH-08:CRANE-01' }] })
    const incident = mapAlertToMobileIncident(page.list[0])
    expect(locate(incident)).toMatchObject({ kind: 'points', points: [{ x: 60, y: 40 }, { x: 30, y: 20 }] })
    expect(locate(incident)?.context).toEqual({ people: [], equipment: map.equipment.slice(0, 2), nearby: [] })
    const partial = locate({ target: 'G-CRANE-01 / 转运车 VEH-08' })
    expect(partial?.points).toEqual([{ x: 30, y: 20 }])
    expect(partial?.label).toContain('部分匹配')
  })

  it('不混合人员和围栏，人员不可用时按围栏主键匹配完整范围', () => {
    const source = { decisionSourceType: 'FENCE', decisionSourceCode: 'F-01' }
    expect(locate({ ...source, target: '仅工号', dedupKey: 'PERSON_BUFFER_WARNING:P-1003:F-01' })?.points).toEqual([{ x: 42, y: 58 }])
    expect(locate({ ...source, dedupKey: 'PERSON_INTRUSION:P-1004:F-01' })).toMatchObject({ kind: 'area', points: polygon })
    expect(locate({ target: '', evidence: { ...personnel, track: [], fence: 'F-01' } })?.kind).toBe('area')
    expect(locate({ target: '', decisionSourceType: 'RULE', decisionSourceCode: 'F-01' })).toBeNull()
  })

  it('AI 检测框不会当作地图坐标，只可使用有准确设备编号的摄像头', () => {
    const incident = mapAlertToMobileIncident({ ...alert, target: '', evidence: { kind: 'ai', boxes: [{ x: 5, y: 9 }], camera: 'CAM-01' } })
    expect(locate(incident)?.points).toEqual([{ x: 0, y: 100 }])
    expect(locate(incident)?.context).toEqual({ people: [], equipment: [map.equipment[2]], nearby: [] })
    const camera = map.equipment[2]!
    expect(resolveAlertLocation(incident, { ...context, equipment: [camera, camera] }, 1)).toBeNull()
  })

  it.each(['赵磊', '装卸区 A', 'P-100', 'P-10030', 'P-1004', 'P-1005', 'VEH-09', 'G-CRANE-01', '吊装作业禁入区', 'F-02'])('不定位无匹配或坐标无效的对象 %s', target => {
    expect(locate({ target })).toBeNull()
  })
})

describe('告警记录与当前地图关联', () => {
  const track = [{ x: 0, y: 100 }, { x: 40, y: 50 }]
  const input = {
    ...alert, decisionSourceType: 'FENCE', dedupKey: 'PERSON_INTRUSION:P-1003:F-01',
    evidence: { ...personnel, track },
  }
  const fence: FenceRecord = { ...context.fences[0]!, kind: '预警区域', tone: 'warning' }
  const current = (id: string, x: number, y: number) => ({
    ...mapPerson({ id, x, y, status: '在线', area: '装卸区 A' }), positionSource: 'snapshot' as const,
  })
  const subject = current('P-1003', 18, 14)
  const inside = current('P-2', 17, 12)
  const edge = current('P-3', 20, 15)
  const buffer = current('P-4', 20.1, 15)
  const people = [
    subject, inside, edge, buffer, current('P-5', 12, 18), current('P-6', 21, 15),
    { ...current('P-7', 17, 12), positionSource: 'expired' as const },
    { ...current('P-8', 17, 12), status: '离线' as const },
    { ...current('P-9', 17, 12), state: 'offline' as const },
    { ...current('P-10', 17, 12), positionSource: 'unknown' as const },
    current('P-11', NaN, 15), current('P-12', 17, 12), current('P-12', 80, 80),
  ]
  const resolve = (fences: FenceRecord[]) => resolveAlertLocation(input, { ...context, fences, people }, 1)

  it('保留历史轨迹、键和标签，其他人员只取实际多边形内部及边界', () => {
    expect(resolve([fence])).toEqual({
      key: 'ALM-1:1', kind: 'track', label: '告警记录轨迹·坐标版本待核对', points: track,
      context: { fence, people: [subject], equipment: [], nearby: [inside, edge] },
    })
  })

  it.each(['预警区域', '设备区域', '危险区域'] as const)('仅按%s已配置的隔离带纳入其他人员', kind => {
    expect(resolve([{ ...fence, kind, bufferDistance: 2 }])?.context?.nearby).toEqual([inside, edge, buffer])
  })

  it('状态无效、边界退化或编号歧义时不展示围栏，也不计算其他人员', () => {
    const legacy = mapFences({ fences: [{ id: fence.id, polygon, tone: 'danger', bufferDistance: 10 }] })
    for (const fences of [legacy, [fence, fence], [{ ...fence, status: '已停用' as const }], [{ ...fence, polygon: [edge, edge, inside] }]]) {
      expect(resolve(fences)?.context).toEqual({ people: [subject], equipment: [], nearby: [] })
      expect(resolveAlertLocation({ ...alert, target: fence.id }, { ...context, fences, people }, 1)).toBeNull()
    }
  })

  it('过期、未知来源或重复编号不作为当前对象，历史记录仍能独立定位', () => {
    for (const candidates of [[{ ...subject, positionSource: 'expired' as const }],
      [{ ...subject, positionSource: 'unknown' as const }], [subject, subject]]) {
      const objects = { ...context, people: candidates, fences: [] }
      expect(resolveAlertLocation(alert, objects, 1)).toBeNull()
      expect(resolveAlertLocation(input, objects, 1)).toStrictEqual({
        key: 'ALM-1:1', kind: 'track', label: '告警记录轨迹·坐标版本待核对', points: track,
      })
    }
  })

  it('不以规则主键、名称或同区人员补齐当前关联', () => {
    const source = { ...input, decisionSourceType: 'RULE', decisionSourceCode: 'F-01', target: '赵磊' }
    expect(resolveAlertLocation(source, { ...context, fences: [fence], people }, 1)?.context)
      .toEqual({ people: [subject], equipment: [], nearby: [] })
    expect(locate({ target: '赵磊', evidence: { ...personnel, track, fence: fence.name } })).not.toHaveProperty('context')
  })
})
