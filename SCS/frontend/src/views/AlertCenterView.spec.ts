import { flushPromises, shallowMount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import AlertCenterView from './AlertCenterView.vue'
import { alertApi } from '@/api/alerts'
import type { AlertEvent } from '@/types/alert'

const live = vi.hoisted(() => ({
  alert: undefined as undefined | ((event: { type: string }) => void),
  reconnect: undefined as undefined | (() => unknown),
}))
const route = vi.hoisted(() => ({ query: {} as Record<string, string> }))

vi.mock('@/api/alerts', () => ({
  alertApi: {
    getAlertMetrics: vi.fn(),
    getAlerts: vi.fn(),
    getAlertDetail: vi.fn(),
  },
}))

vi.mock('@/stores/live', () => ({
  useLiveStore: () => ({
    onAlertEvent: (callback: (event: { type: string }) => void) => {
      live.alert = callback
      return () => { live.alert = undefined }
    },
    onReconnected: (callback: () => unknown) => {
      live.reconnect = callback
      return () => { live.reconnect = undefined }
    },
  }),
}))

vi.mock('vue-router', () => ({
  useRoute: () => route,
  useRouter: () => ({ push: vi.fn() }),
}))

vi.mock('element-plus/es', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn() },
  ElMessageBox: { confirm: vi.fn(), prompt: vi.fn() },
  ElPagination: { name: 'ElPagination', template: '<div />' },
}))
vi.mock('element-plus/es/components/pagination/style/css', () => ({}))
vi.mock('element-plus/es/components/table/style/css', () => ({}))

const METRICS = { total: 1, pending: 0, active: 1, severe: 0, urgent: 0, closed: 0 }
const ROW: AlertEvent = {
  id: 'ALM-1', title: '事件', risk: '一般', eventType: 'AI违规', time: '2026-11-18 10:00:00',
  area: '装卸区 A', target: '王建国', source: 'AI违规', status: '处理中', assignee: '李娜',
  ruleId: 'RULE-01', ruleVersion: 'v1.0', durationSec: 0,
  evidence: { kind: 'system-metric', metrics: [], description: '' },
  linkageAvailable: false, linkage: [], timeline: [],
}

function mountView() {
  return shallowMount(AlertCenterView, {
    global: {
      directives: { loading: {} },
      stubs: { 'el-pagination': true },
    },
  })
}

describe('alert center live refresh', () => {
  beforeEach(() => {
    route.query = {}
    vi.useFakeTimers()
    vi.mocked(alertApi.getAlertMetrics).mockResolvedValue(METRICS)
    vi.mocked(alertApi.getAlerts).mockResolvedValue({ list: [ROW], total: 1, page: 1, pageSize: 10 })
  })

  it('opens the event from the DTS link even when the list does not contain it', async () => {
    route.query = { eventId: 'ALM-DTS', source: 'dts', taskId: 'TASK-1', traceId: 'TRACE-1' }
    vi.mocked(alertApi.getAlertDetail).mockResolvedValue({ ...ROW, id: 'ALM-DTS' })
    const wrapper = mountView()
    await flushPromises()
    expect(alertApi.getAlertDetail).toHaveBeenCalledWith('ALM-DTS')
    expect(wrapper.findComponent({ name: 'AlertDetailDrawer' }).props('alert')?.id).toBe('ALM-DTS')
    wrapper.unmount()
  })
  afterEach(() => {
    vi.useRealTimers()
    vi.clearAllMocks()
  })

  it('ignores non-alert live events so personnel position pushes do not refresh the page', async () => {
    const wrapper = mountView()
    await flushPromises()
    const metricsCalls = vi.mocked(alertApi.getAlertMetrics).mock.calls.length
    const listCalls = vi.mocked(alertApi.getAlerts).mock.calls.length

    live.alert?.({ type: 'person.moved' })
    await vi.advanceTimersByTimeAsync(400)
    await flushPromises()
    expect(vi.mocked(alertApi.getAlertMetrics)).toHaveBeenCalledTimes(metricsCalls)
    expect(vi.mocked(alertApi.getAlerts)).toHaveBeenCalledTimes(listCalls)

    live.alert?.({ type: 'alert.changed' })
    await vi.advanceTimersByTimeAsync(400)
    await flushPromises()
    expect(vi.mocked(alertApi.getAlertMetrics)).toHaveBeenCalledTimes(metricsCalls + 1)
    // one list request + one options request
    expect(vi.mocked(alertApi.getAlerts)).toHaveBeenCalledTimes(listCalls + 2)
    wrapper.unmount()
  })

  it('filters the list by the clicked stat card and clears it on the second click', async () => {
    const wrapper = mountView()
    await flushPromises()
    const overview = wrapper.findComponent({ name: 'AlertOverview' })
    expect(overview.props('selected')).toBe('total')

    overview.vm.$emit('select', 'severe')
    await vi.advanceTimersByTimeAsync(300)
    expect(alertApi.getAlerts).toHaveBeenLastCalledWith(expect.objectContaining({ risk: '严重', status: '未关闭', page: 1 }))
    expect(overview.props('selected')).toBe('severe')

    overview.vm.$emit('select', 'severe')
    await vi.advanceTimersByTimeAsync(300)
    expect(alertApi.getAlerts).toHaveBeenLastCalledWith(expect.objectContaining({ risk: undefined, status: undefined }))
    expect(overview.props('selected')).toBe('total')
    wrapper.unmount()
  })

  it('keeps current rows when the background refresh fails', async () => {
    const wrapper = mountView()
    await flushPromises()
    vi.mocked(alertApi.getAlerts).mockRejectedValue(new Error('network down'))

    live.alert?.({ type: 'alert.changed' })
    await vi.advanceTimersByTimeAsync(400)
    await flushPromises()

    const table = wrapper.findComponent({ name: 'AlertTable' })
    expect(table.props('alerts')).toHaveLength(1)
    expect(wrapper.text()).not.toContain('告警列表加载失败')
    wrapper.unmount()
  })
})
