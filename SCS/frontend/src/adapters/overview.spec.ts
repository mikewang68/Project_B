import { describe, expect, it } from 'vitest'
import {
  mapDistribution,
  mapFeed,
  mapFences,
  mapOverviewMap,
  mapSummary,
  mapTrend,
} from './overview'

describe('overview adapter', () => {
  it('maps summary with demo flags', () => {
    const s = mapSummary({ onDuty: 128, activeAlerts: 9, urgentAlerts: 1, unknown: 1 })
    expect(s.onDuty).toBe(128)
    expect(s.activeAlerts).toBe(9)
    expect(s.pendingAi).toBe(0)
    expect(s.onDutyDemo).toBe(false)
  })

  it('maps map people/equipment with live overlay', () => {
    const map = mapOverviewMap({
      baseDemo: true, liveOverlay: true,
      people: [{ id: 'P-ZHAO', name: '赵磊', team: '装卸一班', status: '在线', battery: 78, area: '装卸区 A', risk: '高风险', state: 'danger', x: 57, y: 26, liveOverlay: true }],
      equipment: [
        { id: 'E-CRANE', name: '1#龙门吊', type: 'crane', state: 'normal', x: 60, y: 22, hookHeight: 9.4 },
        { id: 'E-CAM', name: '监控相机', type: 'camera', state: 'normal', x: 45, y: 84 },
        { id: 'E-DEV', name: '联锁控制柜', type: 'device', state: 'warning', x: 46, y: 86 },
      ],
      fences: [{ id: 'F-1', name: '龙门吊动态禁区', tone: 'danger', area: '龙门吊作业区',
        kind: '危险区域', status: '已生效', polygon: [{ x: 38, y: 5 }, { x: 42, y: 5 }, { x: 38, y: 9 }] }],
    })
    expect(map.people[0]!.liveOverlay).toBe(true)
    expect(map.people[0]!.state).toBe('danger')
    expect(map.equipment[0]!.type).toBe('crane')
    expect(map.equipment[0]!.hookHeight).toBe(9.4)
    expect(map.equipment[1]!.type).toBe('camera')
    expect(map.equipment[2]!.type).toBe('device')
    expect(map.collisionPairs).toEqual([])
    const withPairs = mapOverviewMap({
      collisionPairs: [
        { id: 'VEH-08:CRANE-01', fromId: 'VEH-08', toId: 'CRANE-01', distance: 7.4, relSpeed: 1.2, direction: '接近', risk: '预警', state: 'warning', radarDown: false, live: true },
        { id: 'VEH-07:TIP-02', fromId: 'VEH-07', toId: 'TIP-02', risk: '待确认', state: 'uncertain', radarDown: true },
        { fromId: '', toId: 'CRANE-01' },
      ],
    })
    expect(withPairs.collisionPairs).toHaveLength(2)
    expect(withPairs.collisionPairs?.[0]).toMatchObject({ fromId: 'VEH-08', toId: 'CRANE-01', distance: 7.4, state: 'warning', risk: '预警', live: true })
    expect(withPairs.collisionPairs?.[1]).toMatchObject({ fromId: 'VEH-07', toId: 'TIP-02', distance: undefined, state: 'uncertain', radarDown: true })
    const fences = mapFences(map)
    expect(fences[0]!.polygon).toEqual(map.fences[0]!.polygon)
    expect(fences[0]!.tone).toBe('danger')
    expect(fences[0]!.status).toBe('已生效')
    expect(fences[0]!.bufferDistance).toBeUndefined()
    expect(map.people[0]?.positionSource).toBe('unknown')
  })

  it('keeps receipt time independent of risk overlay and display fields', () => {
    const live = { x: 0, y: 100, status: '在线', braceletStatus: '低电量', positioningQuality: '较低',
      positionSource: 'live', reportedAt: '2026-12-14T09:45:10.123456789+08:00', lastUpdated: '实时', liveOverlay: false }
    const { people } = mapOverviewMap({ people: [live, { ...live, positionSource: 'expired' },
      { x: 0, y: 0, updatedAt: live.reportedAt, lastUpdated: '实时', liveOverlay: true },
      { ...live, x: null }, { ...live, y: NaN }, { ...live, x: 101 }] })
    expect(people).toHaveLength(3)
    expect(people[0]).toMatchObject(live)
    expect(people[1]?.positionSource).toBe('expired')
    expect(people[2]).toMatchObject({ positionSource: 'unknown', status: '未知' })
    expect(people[2]?.reportedAt).toBeUndefined()
    expect(people[2]?.positioningQuality).toBeUndefined()
  })

  it.each([undefined, '实时', '2026-12-14', '2026-12-14T00:00', '2026-02-30T10:00:00Z'])('rejects unverified live time %s', (reportedAt) => {
    const point = mapOverviewMap({ people: [{ x: 0, y: 0, positionSource: 'live', reportedAt }] }).people[0]
    expect(point?.positionSource).toBe('unknown')
    expect(point?.reportedAt).toBeUndefined()
  })

  it('keeps legacy outlines unverified and uses only effective fence metadata', () => {
    const polygon = [{ x: 0, y: 0 }, { x: 10, y: 0 }, { x: 10, y: 20 }]
    const fence = { id: 'F', name: '门区', kind: '授权区域', tone: 'normal', status: '已生效', bufferDistance: 2.75, polygon }
    const rows = mapFences({ fences: [fence, { ...fence, bufferDistance: 0 }, { ...fence, bufferDistance: -1 },
      { ...fence, status: undefined }, { ...fence, status: '草稿' }, { ...fence, status: '已停用' },
      { ...fence, polygon: [polygon[0]] }, { ...fence, polygon: [...polygon, null] }, null] })
    expect(rows).toHaveLength(4)
    expect(rows[0]).toMatchObject(fence)
    expect(rows[1]?.bufferDistance).toBe(0)
    expect(rows[2]?.bufferDistance).toBeUndefined()
    expect(rows[3]).toMatchObject({ polygon, status: '未知' })
    expect(rows[3]?.bufferDistance).toBeUndefined()
  })

  it('shows feed and timeline times with their date', () => {
    const feed = mapFeed({
      list: [{
        id: 'ALM-1', title: '人员越界', level: '紧急', summary: 's',
        time: '2026-09-05T22:14:08+08:00', area: '装卸区 A', objectName: '赵磊', status: '处理中',
        timeline: [{ time: '22:14:08', at: '2026-09-05T22:14:08+08:00', title: '检测', detail: '进行中' }],
      }, { id: 'ALM-2', title: '靠近护栏', level: '预警', time: '2026-09-05T22:15:00+08:00', timeline: [{ time: '22:15:00', title: '检测' }] }],
    })
    expect(feed[0]!.time).toMatch(/09-05 22:14:08$/)
    expect(feed[0]!.timeline[0]!.time).toMatch(/09-05 22:14:08$/)
    expect(feed[1]!.level).toBe('预警')
    expect(feed[1]!.timeline[0]!.time).toBe('22:15:00')
    expect(feed[0]!.timeline[0]!.title).toBe('检测')
  })

  it('maps trend / distribution defensively', () => {
    expect(mapTrend({ demo: true, points: [{ label: '周一', total: 9, high: 2 }] }).points[0]!.total).toBe(9)
    expect(mapDistribution({ items: [{ type: '人员越界', count: 32 }] }).items[0]!.count).toBe(32)
    expect(mapTrend(null).points).toEqual([])
    expect(mapDistribution(null).items).toEqual([])
  })
})
