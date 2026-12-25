import { flushPromises, mount, shallowMount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import SafetyScreenView from './SafetyScreenView.vue'

const live = vi.hoisted(() => ({
  alert: undefined as undefined | ((event: { type: string }) => void),
}))
const incident = vi.hoisted(() => ({
  incidents: [] as unknown[],
  overview: null,
  breachActive: false,
  loadAll: vi.fn().mockResolvedValue(undefined),
  scheduleRefresh: vi.fn(),
  scheduleOverviewRefresh: vi.fn(),
  acknowledgeCritical: vi.fn(),
  spotlightCritical: vi.fn().mockResolvedValue(false),
}))

vi.mock('@/stores/incident', () => ({ useIncidentStore: () => incident }))
vi.mock('@/stores/live', () => ({
  useLiveStore: () => ({
    status: 'connected',
    onAlertEvent: (callback: (event: { type: string }) => void) => {
      live.alert = callback
      return () => { live.alert = undefined }
    },
    onReconnected: () => () => undefined,
  }),
}))
vi.mock('element-plus/es', () => ({
  ElMessage: { info: vi.fn(), error: vi.fn(), success: vi.fn() },
}))
vi.mock('@/components/screen/BigScreenHeader.vue', () => ({ default: { template: '<div />' } }))
vi.mock('@/components/screen/BigScreenMetrics.vue', () => ({ default: { template: '<div />' } }))
vi.mock('@/components/screen/BigScreenMap.vue', () => ({ default: { template: '<div />' } }))
vi.mock('@/components/screen/BigScreenAlertFeed.vue', () => ({ default: { template: '<div />' } }))
vi.mock('@/components/screen/BigScreenTrend.vue', () => ({ default: { template: '<div />' } }))
vi.mock('@/components/screen/BigScreenDeviceHealth.vue', () => ({ default: { template: '<div />' } }))
vi.mock('@/components/screen/CriticalAlertPopup.vue', () => ({ default: { template: '<div />' } }))

describe('safety screen live refresh', () => {
  beforeEach(() => { vi.useFakeTimers() })
  afterEach(() => { vi.useRealTimers(); vi.clearAllMocks() })

  it('ignores non-alert live events', async () => {
    const wrapper = shallowMount(SafetyScreenView)
    await flushPromises()
    expect(incident.loadAll).toHaveBeenCalledTimes(1)

    live.alert?.({ type: 'person.moved' })
    expect(incident.scheduleRefresh).not.toHaveBeenCalled()
    expect(incident.scheduleOverviewRefresh).not.toHaveBeenCalled()

    live.alert?.({ type: 'collision.changed' })
    expect(incident.scheduleRefresh).not.toHaveBeenCalled()
    expect(incident.scheduleOverviewRefresh).toHaveBeenCalledTimes(1)

    live.alert?.({ type: 'alert.changed' })
    expect(incident.scheduleRefresh).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('renders neutral pending state instead of 0 / 0 in BigScreenDeviceHealth when total is zero', async () => {
    const { default: RealBigScreenDeviceHealth } = await vi.importActual<typeof import('@/components/screen/BigScreenDeviceHealth.vue')>(
      '@/components/screen/BigScreenDeviceHealth.vue',
    )
    const wrapper = mount(RealBigScreenDeviceHealth, {
      props: {
        overview: {
          onDuty: 6,
          deviceOnline: 8,
          deviceTotal: 8,
          activeAlerts: 5,
          processingAlerts: 4,
          urgentAlerts: 1,
          severeAlerts: 4,
          closedRate: 25,
          deviceHealth: [
            { name: '摄像头', online: 0, total: 0, demo: false },
            { name: '防碰撞设备', online: 4, total: 4, demo: false },
          ],
          riskTypeDistribution: [],
        } as never,
      },
      global: { stubs: { ElIcon: { template: '<i><slot /></i>' } } },
    })
    const items = wrapper.findAll('.bs-health__item')
    expect(items).toHaveLength(2)
    expect(items[0]!.text()).toContain('待接入')
    expect(items[0]!.text()).not.toContain('0 / 0')
    expect(items[1]!.text()).toContain('4 / 4')
    wrapper.unmount()
  })

  it('CriticalAlertPopup dynamically computes duration from occurredAt, cleans setInterval on unmount, and keeps zero shutdown-command wording (P1-02 & P1-09)', async () => {
    vi.setSystemTime(new Date('2026-12-25T10:00:35+08:00'))
    const { default: RealCriticalAlertPopup } = await vi.importActual<typeof import('@/components/screen/CriticalAlertPopup.vue')>(
      '@/components/screen/CriticalAlertPopup.vue',
    )
    const wrapper = mount(RealCriticalAlertPopup, {
      props: {
        incident: {
          id: 'ALM-CRIT-01',
          title: '2# 翻箱室禁区人员闯入',
          level: '紧急',
          target: '张伟',
          area: '1# 移动翻箱卸料室',
          time: '10:00:10',
          occurredAt: '2026-12-25T10:00:10+08:00',
          status: '待确认',
          source: '人员安全',
          summary: '测试紧急事件',
        } as never,
      },
      global: { stubs: { ElIcon: { template: '<i><slot /></i>' }, Transition: false } },
    })

    // 初始秒数基于 occurredAt 动态计算为 25 秒（而非写死 8 秒），且无"设备停机"越界红线措辞
    expect(wrapper.text()).toContain('25 秒')
    expect(wrapper.text()).not.toContain('设备停机')
    expect(wrapper.text()).toContain('大屏端为只读展示')
    expect(vi.getTimerCount()).toBe(1)

    vi.advanceTimersByTime(3000)
    await flushPromises()
    expect(wrapper.text()).toContain('28 秒')

    // 无有效 occurredAt 时安全兜底从 0 秒起算
    await wrapper.setProps({
      incident: {
        id: 'ALM-CRIT-02',
        title: '无时间戳兜底告警',
        level: '紧急',
        target: 'CRANE-01',
        area: '龙门吊作业区',
        time: '10:00:38',
        status: '待确认',
        source: '设备防碰撞',
        summary: '兜底测试',
      } as never,
    })
    expect(wrapper.text()).toContain('0 秒')
    expect(vi.getTimerCount()).toBe(1)

    // 卸载组件必须 100% 清理定时器，杜绝后台永久泄漏
    wrapper.unmount()
    expect(vi.getTimerCount()).toBe(0)
  })

  it('AiReviewView template eliminates v-html sink and uses safe interpolation (P2-07)', async () => {
    const { default: AiReviewSource } = await import('@/views/AiReviewView.vue?raw')
    expect(AiReviewSource).not.toContain('v-html')
    expect(AiReviewSource).toContain('共 <b>{{ total }}</b> 条事件')
  })

  it('SafetyMap3DLayer hides overlay popup when target leaves viewport or goes behind camera and disposes sunLight shadow map on unmount (P1-10 & P2-06)', async () => {
    const { default: Map3DSource } = await import('@/components/shared/SafetyMap3DLayer.vue?raw')
    expect(Map3DSource).toContain('v-if="showOverlay && popupVisible"')
    expect(Map3DSource).toContain('if (!anchor || !anchor.visible)')
    expect(Map3DSource).toContain('popupVisible.value = false')
    expect(Map3DSource).toContain('sunLight?.shadow?.map?.dispose()')
    expect(Map3DSource).toContain('sunLight?.dispose()')
  })
})
