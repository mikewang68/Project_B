import { flushPromises, shallowMount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import MobileAlertDetail from './MobileAlertDetail.vue'
import { mapAlertToMobileIncident } from '@/adapters/mobileAlert'
import type { AlertEvent, LinkageStep } from '@/types/alert'
import type { MobileIncident } from '@/types/incident'

const auth = vi.hoisted(() => ({ simulatorEnabled: false, canPage: () => true }))
const store = vi.hoisted(() => ({
  incident: undefined as MobileIncident | undefined,
  byId() { return this.incident },
  loadDetail: vi.fn().mockResolvedValue(undefined),
}))
vi.mock('@/stores/auth', () => ({ useAuthStore: () => auth }))
vi.mock('@/stores/incident', () => ({ useIncidentStore: () => store }))
vi.mock('@/api/overview', () => ({ overviewApi: { getMap: vi.fn().mockResolvedValue(undefined) } }))
vi.mock('vue-router', () => ({ useRoute: () => ({ params: { id: 'A' } }), useRouter: () => ({}) }))

async function mountDetail(simulatorEnabled: boolean, linkage: LinkageStep[], extra: Partial<AlertEvent> = {}) {
  auth.simulatorEnabled = simulatorEnabled
  store.incident = mapAlertToMobileIncident({
    id: 'A', title: '越界', risk: '紧急', status: '待处理', target: '赵磊', area: '装卸区 A', assignee: '王建国',
    linkageAvailable: true, linkage, timeline: [], ...extra,
  } as unknown as AlertEvent)
  const wrapper = shallowMount(MobileAlertDetail, {
    global: { directives: { permission: () => {} }, stubs: { RouterLink: true, ElIcon: true } },
  })
  await flushPromises()
  return wrapper.text()
}

const waiting: LinkageStep[] = [{ id: 'plc', label: 'PLC', state: 'wait', detail: '等待回执' }]
const recorded: LinkageStep[] = [{ id: 'sound-light', label: '现场声光提醒', state: 'success', detail: '已触发' }]

describe('移动端紧急告警的联动入口', () => {
  beforeEach(() => vi.clearAllMocks())

  it('模拟关闭且没有联动记录时，不显示联动状态和推送按钮', async () => {
    const text = await mountDetail(false, waiting)
    expect(text).toContain('越界')
    expect(text).not.toContain('紧急联动状态')
    expect(text).not.toContain('推送紧急防护告警通知')
  })

  it('模拟关闭但已有记录时，只展示记录，不再提供推送按钮', async () => {
    const text = await mountDetail(false, recorded)
    expect(text).toContain('紧急联动状态')
    expect(text).not.toContain('防护告警通知已推送')
  })

  it('模拟开启时保留演示入口', async () => {
    const text = await mountDetail(true, waiting)
    expect(text).toContain('推送紧急防护告警通知')
  })
})
