import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { alertApi } from '@/api/alerts'
import { mobileApi } from '@/api/mobile'
import { screenApi } from '@/api/screen'
import { useIncidentStore } from './incident'

vi.mock('@/api/alerts', () => ({ alertApi: { getAlerts: vi.fn() } }))
vi.mock('@/api/mobile', () => ({ mobileApi: { getHome: vi.fn() } }))
vi.mock('@/api/screen', () => ({ screenApi: { getOverview: vi.fn() } }))

function alert(id: string, status: string, risk = '严重') {
  return {
    id, title: id, risk, eventType: '人员越界', time: '10:00:00', occurredAt: '2026-09-04T10:00:00+08:00',
    area: '装卸区 A', target: '', source: '人员安全', status, assignee: '李娜', ruleId: '', ruleVersion: '',
    durationSec: 0, linkageAvailable: false, linkage: [], timeline: [],
  }
}
const pageOf = (list: unknown[], total = list.length) => ({ list, total, page: 1, pageSize: 200 }) as never

describe('incident store counts', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
    vi.mocked(mobileApi.getHome).mockResolvedValue(null as never)
    vi.mocked(screenApi.getOverview).mockResolvedValue(null as never)
  })

  it('counts only alerts dispatched to the field, with waiting for review kept apart', async () => {
    vi.mocked(alertApi.getAlerts).mockResolvedValue(pageOf([
      alert('A', '待确认', '紧急'), alert('B', '待派单'), alert('C', '待处理', '紧急'),
      alert('D', '处理中'), alert('E', '待复核'), alert('F', '已关闭'),
    ]))
    const store = useIncidentStore()
    await store.loadAll()
    expect(alertApi.getAlerts).toHaveBeenCalledTimes(1)
    expect(store.pendingCount).toBe(1)
    expect(store.handling.map((i) => i.id)).toEqual(['D'])
    expect(store.reviewing.map((i) => i.id)).toEqual(['E'])
    expect(store.urgentOpen.map((i) => i.id)).toEqual(['C'])
    expect(store.dispatched).toHaveLength(4)
    // 大屏紧急弹窗仍然覆盖未派单的紧急事件
    expect(store.criticalIncident?.id).toBe('A')
  })

  it('also loads older open alerts that do not fit on the recent page', async () => {
    vi.mocked(alertApi.getAlerts)
      .mockResolvedValueOnce(pageOf([alert('NEW', '已关闭'), alert('MID', '处理中')], 500))
      .mockResolvedValueOnce(pageOf([alert('MID', '处理中'), alert('OLD', '待处理')], 2))
    const store = useIncidentStore()
    await store.loadAll()
    expect(alertApi.getAlerts).toHaveBeenLastCalledWith({ page: 1, pageSize: 200, status: '未关闭' })
    expect(store.incidents.map((i) => i.id)).toEqual(['NEW', 'MID', 'OLD'])
    expect(store.pendingCount).toBe(1)
  })
})
