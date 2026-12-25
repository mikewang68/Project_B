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
})
