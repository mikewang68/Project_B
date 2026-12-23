import { describe, expect, it } from 'vitest'
import { mapLivePositions, mapPerson, mapPersonnelList, mapTrack } from './personnel'

describe('personnel adapter', () => {
  it('maps backend dto to PersonnelRecord, braceletId -> bracelet', () => {
    const p = mapPerson({
      id: 'P-ZHAO', jobNo: 'P-24018', name: '赵磊', team: '装卸一班', area: '装卸区 A',
      braceletId: 'WB-018', battery: 78, status: '在线', braceletStatus: '在线',
      positioningQuality: '优秀', risk: '高风险', state: 'danger', x: 53.5, y: 22.5,
      coordinate: 'A-03', distanceToday: 5.8, alertsToday: 1, lastUpdated: '刚刚', activeAlertIds: ['ALM-1'],
    })
    expect(p.bracelet).toBe('WB-018')
    expect(p.braceletId).toBe('WB-018')
    expect(p.risk).toBe('高风险')
    expect(p.state).toBe('danger')
    expect(p.activeAlertIds).toEqual(['ALM-1'])
  })

  it('fills safe defaults for malformed input', () => {
    const p = mapPerson(undefined)
    expect(p.battery).toBe(0)
    expect(p.risk).toBe('正常')
    expect(p.state).toBe('normal')
    expect(p.activeAlertIds).toBeUndefined()
    expect(p.status).toBe('未知')
    expect(p.braceletStatus).toBeUndefined()
    expect(p.positioningQuality).toBeUndefined()
    expect(p.positionSource).toBe('unknown')
    expect(p.reportedAt).toBeUndefined()
    expect(p.x).toBeNaN()
    expect(p.y).toBeNaN()
  })

  it('keeps rows without coordinates and excludes invalid track and live points', () => {
    const missing = { id: 'a', positionSource: 'snapshot', x: null, y: 2 }
    const origin = { id: 'b', x: 0, y: 0, positionSource: 'snapshot', lastUpdated: '刚刚' }
    const list = [missing, origin, { id: 'c', x: 101, y: 2 }, null]
    const rows = mapPersonnelList({ list }).list
    expect(rows[0]?.x).toBeNaN()
    expect(rows[0]?.positionSource).toBe('unknown')
    expect(rows[1]).toMatchObject(origin)
    expect(rows[1]?.reportedAt).toBeUndefined()
    expect(mapTrack({ points: list })).toEqual([{ x: 0, y: 0, time: '' }])
    expect(mapLivePositions({ list })).toEqual([{ ...origin, battery: 0 }])
  })

  it('preserves the actual receipt time and quality on the personnel list', () => {
    const row = { id: 'a', positionSource: 'live', reportedAt: '2026-12-14T12:01:15.123456789+08:00',
      status: '在线', braceletStatus: '低电量', positioningQuality: '较低', x: 0, y: 100 }
    expect(mapPersonnelList({ list: [row] }).list[0]).toMatchObject(row)
    expect(mapPerson({ ...row, reportedAt: '刚刚' }).positionSource).toBe('unknown')
  })

  it('maps list stats and track / live positions', () => {
    const list = mapPersonnelList({ stats: { online: 6, abnormal: 3, bandOffline: 1, lowBattery: 2 }, list: [{ id: 'a' }, { id: 'b' }] })
    expect(list.stats.online).toBe(6)
    expect(list.list).toHaveLength(2)
    expect(mapTrack({ points: [{ x: 1, y: 2, time: '22:00' }] })[0]!.time).toBe('22:00')
    expect(mapTrack(undefined)).toEqual([])
    const live = mapLivePositions({ list: [{ id: 'a', x: 1, y: 2, battery: 90 }] })
    expect(live[0]!.battery).toBe(90)
  })
})
