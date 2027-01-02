import { flushPromises, shallowMount } from '@vue/test-utils'
import { nextTick, reactive } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import AlertCenterView from './AlertCenterView.vue'
import { alertApi } from '@/api/alerts'
import { downloadFile } from '@/api/download'
import type { AlertEvent } from '@/types/alert'

const live = vi.hoisted(() => ({
  alert: undefined as undefined | ((event: { type: string }) => void),
  reconnect: undefined as undefined | (() => unknown),
}))
const routeState = vi.hoisted(() => ({ current: null as null | { query: Record<string, string> } }))

vi.mock('@/api/alerts', () => ({
  alertApi: {
    getAlertMetrics: vi.fn(),
    getAlerts: vi.fn(),
    getAlertDetail: vi.fn(),
    exportLedger: vi.fn(),
  },
}))

vi.mock('@/api/download', () => ({
  downloadFile: vi.fn(),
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
  useRoute: () => routeState.current!,
  useRouter: () => ({ push: vi.fn() }),
}))

vi.mock('element-plus/es', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn() },
  ElMessageBox: { confirm: vi.fn(), prompt: vi.fn() },
  ElPagination: { name: 'ElPagination', props: ['currentPage', 'total', 'pageSize'], template: '<div />' },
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
      directives: { loading: {}, permission: {} },
      stubs: {
        'el-pagination': true,
        'el-button': { template: '<button type="button" @click="$emit(\'click\')"><slot /></button>' },
        RouterLink: { template: '<a><slot /></a>' },
      },
    },
  })
}

describe('alert center live refresh', () => {
  beforeEach(() => {
    routeState.current = reactive({ query: {} as Record<string, string> })
    vi.useFakeTimers()
    vi.mocked(alertApi.getAlertMetrics).mockResolvedValue(METRICS)
    vi.mocked(alertApi.getAlerts).mockResolvedValue({ list: [ROW], total: 1, page: 1, pageSize: 10 })
    vi.mocked(alertApi.exportLedger).mockResolvedValue(new Blob(['\uFEFF事件号\r\n'], { type: 'text/csv' }))
  })

  it('opens the event from the DTS link even when the list does not contain it', async () => {
    routeState.current!.query = { eventId: 'ALM-DTS', source: 'dts', taskId: 'TASK-1', traceId: 'TRACE-1' }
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

  it('applies status/risk query parameters from overview KPI links immediately on mount', async () => {
    routeState.current!.query = { status: '已确认未关闭' }
    const wrapper = mountView()
    await flushPromises()
    expect(alertApi.getAlerts).toHaveBeenCalledWith(expect.objectContaining({ status: '已确认未关闭', page: 1 }))
    expect(wrapper.findComponent({ name: 'AlertOverview' }).props('selected')).toBe('active')
    wrapper.unmount()
  })

  it('handles preset=high-risk by merging urgent and severe unclosed alerts via existing API', async () => {
    routeState.current!.query = { preset: 'high-risk', status: '未关闭' }
    vi.mocked(alertApi.getAlerts).mockImplementation(async (params) => {
      if (params?.risk === '紧急') {
        return { list: [{ ...ROW, id: 'ALM-U1', risk: '紧急', occurredAt: '2027-01-02T09:10:00+08:00' }], total: 1, page: 1, pageSize: 200 }
      }
      if (params?.risk === '严重') {
        return { list: [{ ...ROW, id: 'ALM-S1', risk: '严重', occurredAt: '2027-01-02T09:05:00+08:00' }], total: 1, page: 1, pageSize: 200 }
      }
      return { list: [ROW], total: 1, page: 1, pageSize: 10 }
    })
    const wrapper = mountView()
    await flushPromises()

    expect(alertApi.getAlerts).toHaveBeenCalledWith(expect.objectContaining({ risk: '紧急', status: '未关闭', page: 1, pageSize: 200 }))
    expect(alertApi.getAlerts).toHaveBeenCalledWith(expect.objectContaining({ risk: '严重', status: '未关闭', page: 1, pageSize: 200 }))
    const table = wrapper.findComponent({ name: 'AlertTable' })
    expect(table.props('alerts').map((a: AlertEvent) => a.id)).toEqual(['ALM-U1', 'ALM-S1'])
    expect(wrapper.findComponent({ name: 'AlertFilters' }).props('presetLabel')).toBe('高风险事件（紧急 + 严重 · 未关闭）')
    wrapper.unmount()
  })

  it('merges urgent and severe CSV exports in preset=high-risk mode with RFC4180 parsing, dedup, desc sort, and single BOM (P1-01)', async () => {
    vi.useRealTimers()
    routeState.current!.query = { preset: 'high-risk', status: '未关闭' }
    const header = '事件号,事件类型,设备,区域,告警,等级,状态,发生时间'
    const urgentCsv = `\uFEFF${header}\r\n`
      + `ALM-U1,设备防碰撞,CRANE-01,装卸区 A,"吊钩接近,\n""紧急""处置",紧急,待确认,2027-01-02T09:10:00+08:00\r\n`
      + `ALM-DUP,人员越界,P-01,装卸区 B,重复事件,紧急,待确认,2027-01-02T09:08:00+08:00\r\n`
    const severeCsv = `\uFEFF${header}\r\n`
      + `ALM-DUP,人员越界,P-01,装卸区 B,重复事件,严重,待确认,2027-01-02T09:08:00+08:00\r\n`
      + `ALM-S1,AI违规,CAM-01,筒仓区,"未戴安全帽,复核",严重,处理中,2027-01-02T01:15:00Z\r\n`
      + `ALM-S2,设备防碰撞,VEH-02,翻箱区,低速接近,严重,待确认,2027-01-02T08:50:00+08:00\r\n`

    vi.mocked(alertApi.exportLedger).mockImplementation(async (params) => {
      if (params?.risk === '紧急') return new Blob([urgentCsv], { type: 'text/csv;charset=utf-8' })
      if (params?.risk === '严重') return new Blob([severeCsv], { type: 'text/csv;charset=utf-8' })
      throw new Error(`unexpected export risk: ${String(params?.risk)}`)
    })

    const wrapper = mountView()
    await flushPromises()

    await wrapper.get('.alert-page-toolbar button').trigger('click')
    await flushPromises()

    expect(alertApi.exportLedger).toHaveBeenCalledTimes(2)
    expect(alertApi.exportLedger).toHaveBeenCalledWith(expect.objectContaining({ risk: '紧急', status: '未关闭' }))
    expect(alertApi.exportLedger).toHaveBeenCalledWith(expect.objectContaining({ risk: '严重', status: '未关闭' }))
    await vi.waitFor(() => {
      expect(downloadFile).toHaveBeenCalledTimes(1)
    })

    const [blob, filename] = vi.mocked(downloadFile).mock.calls[0]!
    expect(filename).toBe('安全事件台账.csv')
    expect(blob).toBeInstanceOf(Blob)
    const rawBytes = await new Promise<Uint8Array>((resolve, reject) => {
      const reader = new FileReader()
      reader.onload = () => resolve(new Uint8Array(reader.result as ArrayBuffer))
      reader.onerror = () => reject(reader.error ?? new Error('FileReader failed'))
      reader.readAsArrayBuffer(blob)
    })
    expect(Array.from(rawBytes.slice(0, 3))).toEqual([0xef, 0xbb, 0xbf])
    const text = new TextDecoder('utf-8', { ignoreBOM: true }).decode(rawBytes)
    expect(text.startsWith('\uFEFF')).toBe(true)
    expect(text.split('\uFEFF')).toHaveLength(2)
    expect(text.split(header)).toHaveLength(2)
    expect(text).toContain('"吊钩接近,\n""紧急""处置"')
    expect(text.match(/ALM-DUP/g)).toHaveLength(1)
    expect(text).not.toContain(',一般,')
    expect(text).not.toContain(',预警,')

    // 2027-01-02T01:15:00Z (=09:15+08:00) > 09:10 > 09:08 > 08:50
    const idxS1 = text.indexOf('ALM-S1')
    const idxU1 = text.indexOf('ALM-U1')
    const idxDup = text.indexOf('ALM-DUP')
    const idxS2 = text.indexOf('ALM-S2')
    expect(idxS1).toBeLessThan(idxU1)
    expect(idxU1).toBeLessThan(idxDup)
    expect(idxDup).toBeLessThan(idxS2)
    wrapper.unmount()
  })

  it('refreshes full list on resetFilters, selectMetric(total), and single-fires on clearHighRiskPreset even when filters equal defaults (P1-02)', async () => {
    routeState.current!.query = { preset: 'high-risk', status: '未关闭' }
    const wrapper = mountView()
    await flushPromises()

    const filtersComp = wrapper.findComponent({ name: 'AlertFilters' })
    expect(filtersComp.props('presetLabel')).toBe('高风险事件（紧急 + 严重 · 未关闭）')

    // Change status to 全部 while staying in highRiskPreset -> presetLabel dynamically omits status
    filtersComp.props('filters').status = '全部'
    await nextTick()
    expect(filtersComp.props('presetLabel')).toBe('高风险事件（紧急 + 严重）')
    await vi.advanceTimersByTimeAsync(300)
    await flushPromises()

    // Now filters already equals DEFAULT_FILTERS; resetFilters must still reload full list
    vi.mocked(alertApi.getAlerts).mockClear()
    filtersComp.vm.$emit('reset')
    await vi.advanceTimersByTimeAsync(300)
    await flushPromises()
    expect(filtersComp.props('presetLabel')).toBe('')
    expect(alertApi.getAlerts).toHaveBeenCalledTimes(1)
    expect(alertApi.getAlerts).toHaveBeenCalledWith(expect.objectContaining({ risk: undefined, status: undefined, page: 1 }))
    wrapper.unmount()

    // selectMetric('total') when highRiskPreset=true and filters==DEFAULT_FILTERS must reload full list
    routeState.current!.query = { preset: 'high-risk', status: '未关闭' }
    const wrapper2 = mountView()
    await flushPromises()
    const filters2 = wrapper2.findComponent({ name: 'AlertFilters' })
    filters2.props('filters').status = '全部'
    await vi.advanceTimersByTimeAsync(300)
    await flushPromises()

    vi.mocked(alertApi.getAlerts).mockClear()
    wrapper2.findComponent({ name: 'AlertOverview' }).vm.$emit('select', 'total')
    await vi.advanceTimersByTimeAsync(300)
    await flushPromises()
    expect(filters2.props('presetLabel')).toBe('')
    expect(alertApi.getAlerts).toHaveBeenCalledTimes(1)
    expect(alertApi.getAlerts).toHaveBeenCalledWith(expect.objectContaining({ risk: undefined, status: undefined, page: 1 }))
    wrapper2.unmount()

    // clearHighRiskPreset triggers exactly 1 list reload (no duplicate loadList call)
    routeState.current!.query = { preset: 'high-risk', status: '未关闭' }
    const wrapper3 = mountView()
    await flushPromises()
    vi.mocked(alertApi.getAlerts).mockClear()
    wrapper3.findComponent({ name: 'AlertFilters' }).vm.$emit('clearPreset')
    await vi.advanceTimersByTimeAsync(300)
    await flushPromises()
    expect(alertApi.getAlerts).toHaveBeenCalledTimes(1)
    expect(alertApi.getAlerts).toHaveBeenCalledWith(expect.objectContaining({ risk: undefined, status: undefined, page: 1 }))
    expect(wrapper3.findComponent({ name: 'AlertOverview' }).props('selected')).toBe('total')
    wrapper3.unmount()
  })

  it('syncs filters on same-page route.query changes while ignoring pure eventId updates and invalid from/to dates (P1-02)', async () => {
    routeState.current!.query = { preset: 'high-risk', status: '未关闭', from: 'not-a-date', to: '2027-99-99' }
    vi.mocked(alertApi.getAlertDetail).mockResolvedValue({ ...ROW, id: 'ALM-99' })
    const wrapper = mountView()
    await flushPromises()

    const filtersComp = wrapper.findComponent({ name: 'AlertFilters' })
    expect(filtersComp.props('filters').from).toBe('')
    expect(filtersComp.props('filters').to).toBe('')
    expect(filtersComp.props('presetLabel')).toBe('高风险事件（紧急 + 严重 · 未关闭）')

    // Invalid raw value directly written to filters.from must not throw RangeError
    vi.mocked(alertApi.getAlerts).mockClear()
    filtersComp.props('filters').from = 'invalid-raw'
    await vi.advanceTimersByTimeAsync(300)
    await flushPromises()
    expect(alertApi.getAlerts).toHaveBeenCalledWith(expect.objectContaining({ from: undefined }))

    // Pure eventId change opens drawer without re-fetching list
    vi.mocked(alertApi.getAlerts).mockClear()
    routeState.current!.query = { preset: 'high-risk', status: '未关闭', from: 'not-a-date', to: '2027-99-99', eventId: 'ALM-99' }
    await vi.advanceTimersByTimeAsync(300)
    await flushPromises()
    expect(alertApi.getAlertDetail).toHaveBeenCalledWith('ALM-99')
    expect(alertApi.getAlerts).not.toHaveBeenCalled()

    // Same-page navigation to /alarms (empty query) resets highRiskPreset and reloads full list
    routeState.current!.query = {}
    await vi.advanceTimersByTimeAsync(300)
    await flushPromises()
    expect(filtersComp.props('presetLabel')).toBe('')
    expect(filtersComp.props('filters').status).toBe('全部')
    expect(alertApi.getAlerts).toHaveBeenCalledWith(expect.objectContaining({ risk: undefined, status: undefined, page: 1 }))
    wrapper.unmount()
  })

  it('sorts high-risk merged alerts by Date.parse(occurredAt) and clamps page when results shrink (P1-02)', async () => {
    routeState.current!.query = { preset: 'high-risk', status: '未关闭' }
    let shrunk = false
    vi.mocked(alertApi.getAlerts).mockImplementation(async (params) => {
      if (params?.risk === '紧急') {
        const list = shrunk
          ? [{ ...ROW, id: 'ALM-U-TOP', risk: '紧急' as const, occurredAt: '2027-01-02T09:30:00+08:00' }]
          : Array.from({ length: 6 }, (_, i) => ({
            ...ROW,
            id: `ALM-U-${i}`,
            risk: '紧急' as const,
            occurredAt: `2027-01-02T09:${String(10 + i).padStart(2, '0')}:00+08:00`,
          }))
        return { list, total: list.length, page: 1, pageSize: 200 }
      }
      if (params?.risk === '严重') {
        const list = shrunk
          ? [{ ...ROW, id: 'ALM-S-TOP', risk: '严重' as const, occurredAt: '2027-01-02T01:35:00Z' }]
          : Array.from({ length: 6 }, (_, i) => ({
            ...ROW,
            id: `ALM-S-${i}`,
            risk: '严重' as const,
            // 01:20Z = 09:20+08:00 -> must sort ahead of 09:15+08:00 via Date.parse
            occurredAt: `2027-01-02T01:${String(15 + i).padStart(2, '0')}:00Z`,
          }))
        return { list, total: list.length, page: 1, pageSize: 200 }
      }
      return { list: [ROW], total: 1, page: 1, pageSize: 10 }
    })

    const wrapper = mountView()
    await flushPromises()

    const table = wrapper.findComponent({ name: 'AlertTable' })
    const firstPageIds = table.props('alerts').map((a: AlertEvent) => a.id)
    expect(firstPageIds).toHaveLength(10)
    expect(firstPageIds[0]).toBe('ALM-S-5') // 01:20Z = 09:20+08:00

    // Go to page 2 (2 items)
    wrapper.findComponent({ name: 'ElPagination' }).vm.$emit('current-change', 2)
    await flushPromises()
    expect(table.props('alerts')).toHaveLength(2)

    // Shrink dataset to 2 items total and trigger live refresh -> page must clamp back to 1 (no blank page)
    shrunk = true
    live.alert?.({ type: 'alert.changed' })
    await vi.advanceTimersByTimeAsync(400)
    await flushPromises()

    expect(table.props('alerts').map((a: AlertEvent) => a.id)).toEqual(['ALM-S-TOP', 'ALM-U-TOP'])
    expect(wrapper.findComponent({ name: 'ElPagination' }).props('currentPage')).toBe(1)
    wrapper.unmount()
  })
})
