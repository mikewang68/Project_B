import { mount, flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import SixLayerInterlockMonitorView from './SixLayerInterlockMonitorView.vue'
import { sixLayerMonitorApi } from '@/api/sixLayerMonitor'
import { usePlatformConfigStore } from '@/stores/platformConfig'

vi.mock('@/api/sixLayerMonitor', () => ({
  sixLayerMonitorApi: {
    overview: vi.fn(),
    events: vi.fn(),
    simulate: vi.fn(),
  },
}))

vi.mock('element-plus/es', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
}))

const mocked = vi.mocked(sixLayerMonitorApi)

describe('SixLayerInterlockMonitorView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mocked.overview.mockResolvedValue({
      boundaryNote: '只读监视：不关闭、不旁路任何联锁',
      totalNodes: 6, normal: 4, abnormal: 1, offline: 1, shielded: 1, openAlerts: 1,
      layers: [
        {
          layerCode: 'L5_WIND', layerNo: 5, name: '风速联锁', description: '风速超限禁止吊载',
          total: 1, normal: 0, abnormal: 1, offline: 0, shielded: 1,
          nodes: [{
            nodeCode: 'CRANE-01:L5', deviceCode: 'CRANE-01', layerCode: 'L5_WIND', layerNo: 5,
            layerName: '风速联锁', state: 'SHIELDED', stateLabel: '联锁被屏蔽', shielded: true,
            detail: '被旁路', source: 'test', lastReportAt: '2026-12-25T02:00:00+08:00', alertId: 'ALM-001',
          }],
        },
      ],
    })
    mocked.events.mockResolvedValue({ list: [], total: 0 })
  })

  it('渲染只读边界提示与六层节点状态', async () => {
    const wrapper = mount(SixLayerInterlockMonitorView, {
      global: { stubs: { RouterLink: { template: '<a><slot /></a>' }, ElButton: { template: '<button><slot /></button>' } } },
    })
    await flushPromises()
    expect(wrapper.text()).toContain('只读监视：不关闭、不旁路任何联锁')
    expect(wrapper.text()).toContain('风速联锁')
    expect(wrapper.text()).toContain('联锁被屏蔽')
    expect(wrapper.text()).toContain('CRANE-01')
  })

  it('自动选中当前租户首台真实设备而非硬编码 CRANE-01；空设备列表禁用模拟（HC-11）', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    mocked.overview.mockResolvedValue({
      boundaryNote: '只读监视',
      totalNodes: 1, normal: 1, abnormal: 0, offline: 0, shielded: 0, openAlerts: 0,
      layers: [{
        layerCode: 'L5_WIND', layerNo: 5, name: '风速联锁', description: '风速超限禁止吊载',
        total: 1, normal: 1, abnormal: 0, offline: 0, shielded: 0,
        nodes: [{
          nodeCode: 'EQ-CUSTOM-09:L5', deviceCode: 'EQ-CUSTOM-09', layerCode: 'L5_WIND', layerNo: 5,
          layerName: '风速联锁', state: 'ACTIVE', stateLabel: '正常生效', shielded: false,
          detail: '正常', source: 'plc', lastReportAt: '2026-12-25T02:00:00+08:00',
        }],
      }],
    })
    mocked.simulate.mockResolvedValue({} as never)
    const wrapper = mount(SixLayerInterlockMonitorView, {
      global: { plugins: [pinia], stubs: { RouterLink: { template: '<a><slot /></a>' }, ElButton: { template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>', props: ['disabled'] } } },
    })
    await flushPromises()
    const deviceSelect = wrapper.find('.im-sim-bar select')
    expect((deviceSelect.element as HTMLSelectElement).value).toBe('EQ-CUSTOM-09')
    expect(wrapper.text()).not.toContain('CRANE-01')

    await wrapper.findAll('.im-sim-buttons button')[0]!.trigger('click')
    await flushPromises()
    expect(mocked.simulate).toHaveBeenCalledWith({ deviceCode: 'EQ-CUSTOM-09', layer: 'L5_WIND', scenario: 'shielded' })

    // 空列表展示清晰空态并禁用模拟按钮
    mocked.overview.mockResolvedValue({
      boundaryNote: '只读监视',
      totalNodes: 0, normal: 0, abnormal: 0, offline: 0, shielded: 0, openAlerts: 0,
      layers: [{ layerCode: 'L5_WIND', layerNo: 5, name: '风速联锁', description: '风速', total: 0, normal: 0, abnormal: 0, offline: 0, shielded: 0, nodes: [] }],
    })
    const emptyWrapper = mount(SixLayerInterlockMonitorView, {
      global: { plugins: [pinia], stubs: { RouterLink: { template: '<a><slot /></a>' }, ElButton: { template: '<button :disabled="disabled"><slot /></button>', props: ['disabled'] } } },
    })
    await flushPromises()
    expect(emptyWrapper.text()).toContain('当前作用域暂无设备')
    expect(emptyWrapper.find('.im-sim-bar select').attributes('disabled')).toBeDefined()
    expect(emptyWrapper.findAll('.im-sim-buttons button')[0]!.attributes('disabled')).toBeDefined()
  })

  it('轮询间隔读取 platformConfig.heartbeatIntervalMs（HC-11）', async () => {
    vi.useFakeTimers()
    try {
      const pinia = createPinia()
      setActivePinia(pinia)
      const cfg = usePlatformConfigStore()
      cfg.applyEffectiveConfig({
        projectId: 'P1', regionId: 'R1', subsystemCode: 'SCS', source: 'SYS',
        values: { 'monitor.heartbeat.intervalMs': '12000' },
        refreshedAt: '2026-12-25T02:00:00Z',
      })
      const wrapper = mount(SixLayerInterlockMonitorView, {
        global: { plugins: [pinia], stubs: { RouterLink: { template: '<a><slot /></a>' }, ElButton: { template: '<button><slot /></button>' } } },
      })
      await flushPromises()
      expect(mocked.overview).toHaveBeenCalledTimes(1)

      await vi.advanceTimersByTimeAsync(11_000)
      expect(mocked.overview).toHaveBeenCalledTimes(1)

      await vi.advanceTimersByTimeAsync(1_500)
      expect(mocked.overview).toHaveBeenCalledTimes(2)
      wrapper.unmount()
    } finally {
      vi.useRealTimers()
    }
  })
})
