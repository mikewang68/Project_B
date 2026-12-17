import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mapAlertToMobileIncident } from '@/adapters/mobileAlert'
import { mapFeedItem, mapOverviewMap } from '@/adapters/overview'
import MobileAlertDetail from '@/components/mobile/MobileAlertDetail.vue'
import SafetyOverview from '@/components/overview/SafetyOverview.vue'
import SafetyScreenView from './SafetyScreenView.vue'
import type { MapLocation } from '@/types/mapLocation'
import type { MobileIncident } from '@/types/incident'

const api = vi.hoisted(() => ({
  getMap: vi.fn(), getFeed: vi.fn(), getAlertDetail: vi.fn(), fullDetail: vi.fn(), canPage: vi.fn(),
  getSummary: async () => ({ onDuty: 1, activeAlerts: 2, processingAlerts: 0, urgentAlerts: 0, severeAlerts: 0 }),
  getDistribution: async () => ({ items: [] }), getTrend: async () => ({ points: [], demo: false }),
}))
const store = vi.hoisted(() => ({
  incidents: [] as MobileIncident[], get criticalIncident() { return this.incidents[0] },
  breachActive: true, loadAll: vi.fn(), loadDetail: vi.fn(), acknowledgeCritical: vi.fn(),
  byId(id: string) { return this.incidents.find(item => item.id === id) },
}))
vi.mock('@/api/overview', () => ({ overviewApi: api }))
vi.mock('@/api/alerts', () => ({ alertApi: { getAlertDetail: api.fullDetail } }))
vi.mock('@/api/screen', () => ({ screenApi: { getOverview: async () => ({}) } }))
vi.mock('@/stores/auth', () => ({ useAuthStore: () => ({ canPage: api.canPage }) }))
vi.mock('@/stores/incident', () => ({ useIncidentStore: () => store }))
vi.mock('@/stores/live', () => ({ useLiveStore: () => ({ onAlertEvent: vi.fn(), onReconnected: vi.fn() }) }))
vi.mock('@/api/live', () => ({ sharedLiveSocket: { connect: vi.fn(), onMessage: vi.fn() } }))
vi.mock('vue-router', () => ({ useRoute: () => ({ params: { id: 'A' } }), useRouter: () => ({}) }))
vi.mock('@/components/shared/SafetyMapCanvas.vue', () => ({ default: { name: 'SafetyMapCanvas', props: ['location'], template: '<div />' } }))

const global = {
  directives: { permission: () => {} },
  stubs: {
    ElIcon: true, RouterLink: true, SafetyStatCard: true, RiskTrendChart: true, RiskDistributionChart: true,
    DeviceHealth: true, LoadingAreaPanel: true, BigScreenHeader: true, BigScreenMetrics: true,
    BigScreenTrend: true, BigScreenDeviceHealth: true, AlertEvidence: true, AlertTimeline: true,
    MobileTreatmentForm: true, MobileEscalateDialog: true,
    ElDrawer: { props: ['modelValue'], template: '<aside v-if="modelValue"><slot /></aside>' },
  },
}
const record = { id: 'A', title: '越界', target: '赵磊（P-1）', status: '待处理', evidence: { kind: 'personnel', track: [{ x: 4, y: 5 }], bandState: '' } }
const unknown = { id: 'B', title: '无编号', target: '赵磊', area: '装卸区' }
let wrapper: VueWrapper
function location(): MapLocation | null {
  return wrapper.getComponent({ name: 'SafetyMapCanvas' }).props('location') as MapLocation | null
}

beforeEach(() => {
  store.incidents = [record, unknown].map(mapAlertToMobileIncident)
  const feed = [record, unknown].map(item => mapFeedItem({ ...item, objectName: item.target }))
  api.getFeed.mockResolvedValue(feed)
  api.getAlertDetail.mockImplementation(async id => feed.find(item => item.id === id))
  api.fullDetail.mockResolvedValue(record)
  api.canPage.mockReturnValue(true)
  api.getMap.mockResolvedValue(mapOverviewMap({ people: [{
    id: 'P-1', name: '赵磊', area: '装卸区', x: 10, y: 20, status: '在线', positionSource: 'snapshot',
  }] }))
  store.loadDetail.mockResolvedValue(store.incidents[0])
})
afterEach(() => { wrapper.unmount(); vi.clearAllMocks(); vi.clearAllTimers() })

describe('三端告警地图入口', () => {
  it('首页点击告警自动定位并保留详情，再次查看地图重新聚焦', async () => {
    wrapper = mount(SafetyOverview, { global })
    await flushPromises()
    await wrapper.get('.realtime-alert-item').trigger('click')
    await flushPromises()
    const first = location()
    expect(first?.points).toEqual(record.evidence.track)
    expect(wrapper.get('aside').text()).toContain('告警记录点（约）')
    await wrapper.get('aside button').trigger('click')
    expect(wrapper.find('aside').exists()).toBe(false)
    expect(location()?.key).not.toBe(first?.key)
  })

  it('首页仅有概览权限时按对象编号定位，旧详情晚到不会覆盖新告警', async () => {
    api.canPage.mockReturnValue(false)
    wrapper = mount(SafetyOverview, { global })
    await flushPromises()
    const [first, second] = wrapper.findAll('.realtime-alert-item')
    await first!.trigger('click')
    await flushPromises()
    expect(location()?.points).toEqual([{ x: 10, y: 20 }])
    expect(api.fullDetail).not.toHaveBeenCalled()
    let finish!: (detail: unknown) => void
    api.getAlertDetail.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    await first!.trigger('click')
    await second!.trigger('click')
    finish(record)
    await flushPromises()
    expect(location()).toBeNull()
    expect(wrapper.get('aside').text()).toContain('无可用告警坐标')
    expect(wrapper.get('aside').text()).toContain(unknown.title)
  })

  it('大屏列表和紧急弹窗均定位所选事件，定位不触发已读，未命中时移除上次位置', async () => {
    wrapper = mount(SafetyScreenView, { global })
    await flushPromises()
    const [first, second] = wrapper.findAll('.bs-locate')
    await first!.trigger('click')
    const initial = location()
    expect(initial?.points).toEqual(record.evidence.track)
    await wrapper.get('.bs-critical__locate').trigger('click')
    expect(location()?.key).not.toBe(initial?.key)
    expect(store.acknowledgeCritical).not.toHaveBeenCalled()
    expect(wrapper.get('.bs-critical').classes()).toContain('is-viewing-map')
    await second!.trigger('click')
    expect(location()).toBeNull()
    expect(wrapper.text()).toContain('无可用告警坐标')
    await wrapper.get('.bs-critical__ack').trigger('click')
    expect(store.acknowledgeCritical).toHaveBeenCalledOnce()
  })

  it('地图延迟加载时按最后选择的告警定位，完整详情失败时保留概览', async () => {
    let finish!: (map: unknown) => void
    api.getMap.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    api.fullDetail.mockRejectedValueOnce(new Error('无法读取证据'))
    wrapper = mount(SafetyOverview, { global })
    await flushPromises()
    await wrapper.get('.realtime-alert-item').trigger('click')
    await flushPromises()
    expect(location()).toBeNull()
    expect(wrapper.get('aside').text()).toContain(record.title)
    finish(mapOverviewMap({ people: [{ id: 'P-1', x: 30, y: 40, status: '在线', positionSource: 'snapshot' }] }))
    await flushPromises()
    expect(location()?.points).toEqual([{ x: 30, y: 40 }])
    expect(location()?.label).toContain('人员当前地图位置')
  })

  it('移动详情地图加载失败仍展示记录点和接单，展开时重新定位', async () => {
    api.getMap.mockRejectedValueOnce(new Error('offline'))
    wrapper = mount(MobileAlertDetail, { global })
    await flushPromises()
    const first = location()
    expect(first?.points).toEqual(record.evidence.track)
    expect(wrapper.get('.m-action-bar').text()).toContain('接单')
    const details = wrapper.get('details[open]')
    for (const open of [false, true]) {
      ;(details.element as HTMLDetailsElement).open = open
      await details.trigger('toggle')
      await flushPromises()
    }
    expect(location()?.key).not.toBe(first?.key)
    expect(api.getMap).toHaveBeenCalledTimes(2)
  })

  it('移动详情不使用同区域人员或模拟位置', async () => {
    store.incidents = [mapAlertToMobileIncident({ ...unknown, id: 'A' })]
    wrapper = mount(MobileAlertDetail, { global })
    await flushPromises()
    expect(wrapper.find('.m-mini-map').exists()).toBe(false)
    expect(wrapper.text()).toContain('无可用告警坐标')
  })
})
