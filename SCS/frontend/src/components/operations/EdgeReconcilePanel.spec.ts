import { mount, flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import EdgeReconcilePanel from './EdgeReconcilePanel.vue'
import { edgeReconcileApi } from '@/api/edgeReconcile'

vi.mock('@/api/edgeReconcile', () => ({
  edgeReconcileApi: { list: vi.fn(), submit: vi.fn(), simulate: vi.fn(), detail: vi.fn() },
}))

vi.mock('element-plus/es', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
}))

const mocked = vi.mocked(edgeReconcileApi)

function batchFixture(overrides: Record<string, unknown> = {}) {
  return {
    batchId: 'B-100', source: 'edge-gateway', expectedCount: 5, receivedCount: 3,
    acceptedCount: 2, duplicateCount: 1, outOfOrderCount: 0, rejectedCount: 0,
    missingCount: 2, missingRanges: ['3-4'], payloadDigest: 'abcdef0123456789abcdef0123456789',
    expectedDigest: null, digestMatch: null, consistent: false,
    startedAt: '2026-12-25T02:00:00+08:00', completedAt: '2026-12-25T02:01:00+08:00',
    replayDurationMs: 60000, slaMet: true, items: [], warnings: [], simulated: false,
    ...overrides,
  }
}

describe('EdgeReconcilePanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mocked.list.mockResolvedValue({
      list: [batchFixture() as never],
      sla: { batchCount: 1, slaMetCount: 1, slaBreachedCount: 0, consistentCount: 0, inconsistentCount: 1, slaThresholdMs: 300000 },
      simulatorEnabled: false,
    })
    mocked.simulate.mockResolvedValue(batchFixture({ batchId: 'DEMO-NORMAL-1', simulated: true }) as never)
  })

  it('生产模式（simulatorEnabled=false）隐藏演示按钮，仅渲染真实核验列表与刷新按钮', async () => {
    const wrapper = mount(EdgeReconcilePanel)
    await flushPromises()
    expect(wrapper.text()).toContain('补传一致性核验')
    expect(wrapper.text()).toContain('B-100')
    expect(wrapper.text()).toContain('应收')
    expect(wrapper.text()).toContain('实收')
    expect(wrapper.text()).toContain('去重')
    expect(wrapper.text()).toContain('乱序')
    expect(wrapper.text()).toContain('缺失')
    const badgeTexts = wrapper.findAll('.edge-reconcile__badge').map(b => b.text())
    expect(badgeTexts).toContain('核验不一致')
    expect(badgeTexts).toContain('已计算摘要（未提供期望值）')
    expect(badgeTexts).not.toContain('SHA-256 一致')
    expect(badgeTexts).not.toContain('SHA-256 不一致')
    expect(wrapper.text()).toContain('≤5min 达标')
    expect(wrapper.text()).toContain('缺失号段：3-4')
    expect(wrapper.text()).toContain('真实数据')

    const labels = wrapper.findAll('button').map(b => b.text())
    expect(labels).toContain('刷新')
    expect(labels).not.toContain('正常补传')
    expect(labels).not.toContain('含重复与乱序')
    expect(labels).not.toContain('缺失与超时')
  })

  it('演示开启（simulatorEnabled=true）时展示三种场景并走隔离 simulate 端点，刷新后仍保持「演示模拟」而非真实数据', async () => {
    mocked.list.mockResolvedValue({
      list: [batchFixture() as never],
      sla: { batchCount: 1, slaMetCount: 1, slaBreachedCount: 0, consistentCount: 0, inconsistentCount: 1, slaThresholdMs: 300000 },
      simulatorEnabled: true,
    })
    const wrapper = mount(EdgeReconcilePanel)
    await flushPromises()

    const labels = wrapper.findAll('button').map(b => b.text())
    expect(labels).toContain('正常补传')
    expect(labels).toContain('含重复与乱序')
    expect(labels).toContain('缺失与超时')

    mocked.list.mockResolvedValue({
      list: [batchFixture({ batchId: 'DEMO-NORMAL-1', simulated: true, consistent: true }) as never],
      sla: { batchCount: 0, slaMetCount: 0, slaBreachedCount: 0, consistentCount: 0, inconsistentCount: 0, slaThresholdMs: 300000 },
      simulatorEnabled: true,
    })
    await wrapper.findAll('button').find(b => b.text() === '正常补传')!.trigger('click')
    await flushPromises()
    expect(mocked.simulate).toHaveBeenCalledTimes(1)
    expect(mocked.simulate).toHaveBeenCalledWith('normal')
    expect(mocked.submit).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('演示模拟')
    expect(wrapper.text()).toContain('DEMO-NORMAL-1')

    // 模拟刷新页面重新挂载：后端返回的 simulated=true 依然标「演示模拟」，绝不伪装成绿色「真实数据」
    const reloaded = mount(EdgeReconcilePanel)
    await flushPromises()
    expect(reloaded.text()).toContain('DEMO-NORMAL-1')
    expect(reloaded.text()).toContain('演示模拟')
    expect(reloaded.text()).not.toContain('真实数据')
  })

  it('未提供 expectedDigest 时显示中性摘要文案，提供时准确区分一致与不一致（P1-16）', async () => {
    mocked.list.mockResolvedValue({
      list: [
        batchFixture({ batchId: 'B-NULL', consistent: true, missingCount: 0, missingRanges: [], expectedDigest: null, digestMatch: null }) as never,
        batchFixture({ batchId: 'B-OK', consistent: true, missingCount: 0, missingRanges: [], expectedDigest: 'abc', digestMatch: true }) as never,
        batchFixture({ batchId: 'B-BAD', consistent: false, missingCount: 0, missingRanges: [], expectedDigest: 'xyz', digestMatch: false }) as never,
      ],
      sla: { batchCount: 3, slaMetCount: 3, slaBreachedCount: 0, consistentCount: 2, inconsistentCount: 1, slaThresholdMs: 300000 },
      simulatorEnabled: false,
    })
    const wrapper = mount(EdgeReconcilePanel)
    await flushPromises()
    const items = wrapper.findAll('.edge-reconcile__item')
    expect(items).toHaveLength(3)
    expect(items[0]!.text()).toContain('核验一致')
    expect(items[0]!.text()).toContain('已计算摘要（未提供期望值）')
    expect(items[0]!.findAll('.edge-reconcile__badge')[1]!.attributes('data-ok')).toBe('neutral')
    expect(items[1]!.text()).toContain('核验一致')
    expect(items[1]!.text()).toContain('SHA-256 一致')
    expect(items[1]!.findAll('.edge-reconcile__badge')[1]!.attributes('data-ok')).toBe('true')
    expect(items[2]!.text()).toContain('核验不一致')
    expect(items[2]!.text()).toContain('SHA-256 不一致')
    expect(items[2]!.findAll('.edge-reconcile__badge')[1]!.attributes('data-ok')).toBe('false')
  })

  it('无数据时展示中文空态', async () => {
    mocked.list.mockResolvedValue({ list: [], sla: {}, simulatorEnabled: false })
    const wrapper = mount(EdgeReconcilePanel)
    await flushPromises()
    expect(wrapper.text()).toContain('暂无补传核验记录')
  })
})
