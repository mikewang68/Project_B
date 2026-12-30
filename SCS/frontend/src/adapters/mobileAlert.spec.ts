import { describe, expect, it } from 'vitest'
import { isDispatched, linkageSummary, mapAlertToMobileIncident, mapMobileStatus, screenStatus, targetPersonId } from './mobileAlert'

function baseDto(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    id: 'ALM-20260904-005',
    title: '人员翻越护栏',
    risk: '严重',
    eventType: '人员越界',
    time: '22:14:08',
    occurredAt: '2026-09-04T22:14:08+08:00',
    area: '装卸区 A',
    target: '赵磊',
    source: '人员安全',
    status: '待处理',
    assignee: '王建国',
    ruleId: 'RULE-PER-001',
    ruleVersion: 'v3.2',
    durationSec: 8,
    linkageAvailable: false,
    linkage: [],
    timeline: [{ time: '22:14:08', text: '检测到人员进入危险区域', state: 'done' }],
    ...overrides,
  }
}

describe('mapMobileStatus', () => {
  it('maps main status + mobile stage to the six mobile statuses', () => {
    expect(mapMobileStatus('待处理')).toBe('待接单')
    expect(mapMobileStatus('待处理', 'PENDING')).toBe('待接单')
    expect(mapMobileStatus('待处理', 'ACCEPTED')).toBe('已接单')
    expect(mapMobileStatus('待处理', 'ARRIVED')).toBe('已到场')
    expect(mapMobileStatus('处理中')).toBe('处理中')
    expect(mapMobileStatus('待复核')).toBe('待复核')
    expect(mapMobileStatus('已关闭')).toBe('已关闭')
    expect(mapMobileStatus('待确认')).toBe('待接单')
  })
})

describe('mapAlertToMobileIncident', () => {
  it('keeps the same alert id across the three clients and shows the date with the time', () => {
    const m = mapAlertToMobileIncident(baseDto())
    expect(m.id).toBe('ALM-20260904-005')
    expect(m.alertStatus).toBe('待处理')
    expect(m.status).toBe('待接单')
    expect(m.time).toMatch(/09-04 22:14$/)
  })

  it('retains map references without synthesizing an event position', () => {
    const source = { dedupKey: 'PERSON_INTRUSION:P-1:F-2', decisionSourceType: 'FENCE', decisionSourceCode: 'F-2' }
    const incident = mapAlertToMobileIncident(baseDto(source))
    expect(incident).toMatchObject(source)
    expect(incident).not.toHaveProperty('pos')
    expect(incident).not.toHaveProperty('distanceM')
  })

  it('projects accepted/arrived timestamps and mobile stage', () => {
    const m = mapAlertToMobileIncident(baseDto({
      status: '待处理',
      mobileStage: 'ARRIVED',
      acceptedAt: '2026-09-04T22:15:00+08:00',
      arrivedAt: '2026-09-04T22:18:30+08:00',
    }))
    expect(m.status).toBe('已到场')
    expect(m.acceptTime).toMatch(/09-04 22:15$/)
    expect(m.arriveTime).toMatch(/09-04 22:18$/)
  })

  it('projects the 7-step linkage into the mobile three-state card', () => {
    const m = mapAlertToMobileIncident(baseDto({
      linkageAvailable: true,
      linkage: [
        { id: 'sound-light', label: '现场声光', state: 'success' },
        { id: 'shutdown', label: '推送紧急防护告警通知（非停机指令）', state: 'failed' },
        { id: 'plc', label: '等待本地 PLC 本体保护回执', state: 'wait' },
      ],
    }))
    expect(m.linkage?.soundLight).toBe('done')
    expect(m.linkage?.shutdown).toBe('failed')
    expect(m.linkage?.plc).toBe('idle')
    expect(m.linkage?.requested).toBe(true)
  })

  it('projects treatment measures and never turns attachment text into photos', () => {
    const m = mapAlertToMobileIncident(baseDto({
      status: '待复核',
      treatment: {
        measures: ['人员已撤离', '设备已停止'],
        result: '风险已解除',
        attachment: '现场照片 2 张（Mock）',
        note: '',
        submitTime: '22:30:00',
        handler: '王建国',
      },
    }))
    expect(m.measures).toEqual(['人员已撤离', '设备已停止'])
    expect(m.riskCleared).toBe(true)
    expect(m.photos).toEqual([])
    expect(m.submitTime).toBe('22:30')
  })
})

describe('isDispatched', () => {
  it('keeps alerts still handled by the back office out of the mobile to-do list', () => {
    expect((['待确认', '已确认', '待派单'] as const).map((alertStatus) => isDispatched({ alertStatus }))).toEqual([false, false, false])
    expect((['待处理', '处理中', '待复核', '已关闭'] as const).every((alertStatus) => isDispatched({ alertStatus }))).toBe(true)
  })
})

describe('screenStatus', () => {
  it('shows the back-office status until the alert is dispatched', () => {
    expect(screenStatus({ alertStatus: '待确认', status: '待接单' })).toBe('待确认')
    expect(screenStatus({ alertStatus: '待处理', status: '已到场' })).toBe('已到场')
  })
})

describe('linkageSummary', () => {
  const idle = { soundLight: 'idle', shutdown: 'idle', plc: 'idle', requested: false } as const

  it('does not claim a linkage that never happened', () => {
    expect(linkageSummary(undefined)).toBe('该事件没有联动')
    expect(linkageSummary(idle)).toBe('尚未触发联动')
  })

  it('reports only the receipts that arrived', () => {
    expect(linkageSummary({ ...idle, requested: true, soundLight: 'done', plc: 'running' })).toBe('现场声光已触发 · 等待设备侧回执')
    expect(linkageSummary({ ...idle, requested: true, soundLight: 'done', plc: 'done' })).toBe('现场声光已触发 · 已收到设备侧回执')
    expect(linkageSummary({ ...idle, requested: true, soundLight: 'done', plc: 'failed' })).toBe('联动异常，需人工现场确认')
    expect(linkageSummary({ ...idle, requested: true, soundLight: 'failed', takeover: true })).toBe('已记录人工现场确认')
    expect(linkageSummary({ ...idle, requested: true, soundLight: 'done', soundLightOnly: true, soundLightDetail: '三色灯已回读' })).toBe('三色灯已回读')
  })
})

describe('targetPersonId', () => {
  it('reads the person id out of a person target and nothing out of other targets', () => {
    expect(targetPersonId('赵磊（P-1003）')).toBe('P-1003')
    expect(targetPersonId('李娜（p-23007）')).toBe('P-23007')
    expect(targetPersonId('龙门吊 G-CRANE-01')).toBe('')
    expect(targetPersonId('赵磊')).toBe('')
  })
})
