import { flushPromises, shallowMount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { ElMessage } from 'element-plus/es'
import OperationsView from './OperationsView.vue'
import EdgeNodeDrawer from '@/components/operations/EdgeNodeDrawer.vue'
import OpsOverview from '@/components/operations/OpsOverview.vue'
import EdgeNodeCard from '@/components/operations/EdgeNodeCard.vue'
import DeviceHealthPanel from '@/components/operations/DeviceHealthPanel.vue'

const api = vi.hoisted(() => ({ maintain: vi.fn(), reconnectDevice: vi.fn(), edgeNodes: vi.fn(), interfaces: vi.fn(async () => ({ list: [] as unknown[] })) }))
vi.mock('@/api/operations', () => ({
  operationsApi: {
    link: async () => ({ state: 'online' }),
    edgeNodes: api.edgeNodes, devices: async () => ({ list: [] }), interfaces: api.interfaces,
    events: async () => ({ list: [] }), localEvents: async () => ({ list: [] }),
    maintain: api.maintain, reconnectDevice: api.reconnectDevice,
  },
}))
vi.mock('@/api/live', () => ({ sharedLiveSocket: { onMessage: () => () => {} } }))
vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }) }))

async function mountView() {
  const wrapper = shallowMount(OperationsView, { global: { stubs: { RouterLink: true } } })
  await flushPromises()
  return wrapper
}

describe('运维页打开节点详情', () => {
  const nodeAt = (lastHeartbeat: string) => ({ list: [{ id: 'EDGE-02', name: '边缘节点 · 二号', status: 'ONLINE', cloudConnected: true, lastHeartbeat }] })

  beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
  })

  it('点开时重新读取，抽屉显示新读到的数据；读取失败则标明是旧内容', async () => {
    vi.spyOn(console, 'warn').mockImplementation(() => {})
    api.edgeNodes.mockResolvedValueOnce(nodeAt('2026-12-30T08:00:00+08:00')).mockResolvedValueOnce(nodeAt('2026-12-30T10:00:00+08:00'))
    const wrapper = await mountView()
    const card = wrapper.getComponent(EdgeNodeCard)
    const drawer = wrapper.getComponent(EdgeNodeDrawer)
    card.vm.$emit('detail', card.props('node'))
    await flushPromises()
    expect(drawer.props()).toMatchObject({ modelValue: true, stale: false })
    expect(drawer.props('node')?.lastHeartbeat).toBe('2026-12-30T10:00:00+08:00')

    api.edgeNodes.mockRejectedValueOnce(new Error('超时'))
    card.vm.$emit('detail', card.props('node'))
    await flushPromises()
    expect(drawer.props('stale')).toBe(true)
    expect(drawer.props('node')?.id).toBe('EDGE-02')
  })
})

describe('运维页的心跳超时提醒', () => {
  const nodeAt = (lastHeartbeat: string) => ({ list: [{ id: 'EDGE-02', name: '边缘节点 · 二号', status: 'ONLINE', cloudConnected: true, lastHeartbeat }] })
  const minutes = async (n: number) => { await vi.advanceTimersByTimeAsync(n * 60_000) }

  beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
    vi.useFakeTimers()
    vi.setSystemTime(new Date('2026-12-30T10:00:00+08:00'))
  })
  afterEach(() => vi.useRealTimers())

  it('页面开着时每分钟重读，心跳停住 5 分钟后出现提醒，在线数不变', async () => {
    api.edgeNodes.mockResolvedValue(nodeAt('2026-12-30T10:00:00+08:00'))
    const wrapper = await mountView()
    const warning = () => wrapper.getComponent(EdgeNodeCard).props('node').heartbeatWarning
    const online = () => wrapper.getComponent(OpsOverview).props('items').find((item) => item.key === 'edge')?.value
    await minutes(5)
    expect(warning()).toBe('')
    await minutes(1)
    expect(warning()).toContain('心跳已 6 分')
    expect(online()).toBe('1 / 1 在线')

    api.edgeNodes.mockResolvedValue(nodeAt('2026-12-30T10:06:50+08:00'))
    await minutes(1)
    expect(warning()).toBe('')
    wrapper.unmount()
  })

  it('读不到新数据时不因为时间流逝误报；切到后台或离开页面后停止读取', async () => {
    vi.spyOn(console, 'warn').mockImplementation(() => {})
    api.edgeNodes.mockResolvedValueOnce(nodeAt('2026-12-30T10:00:00+08:00')).mockRejectedValue(new Error('超时'))
    const wrapper = await mountView()
    await minutes(10)
    expect(wrapper.getComponent(EdgeNodeCard).props('node').heartbeatWarning).toBe('')
    expect(wrapper.getComponent(EdgeNodeDrawer).props('stale')).toBe(true)

    const calls = api.edgeNodes.mock.calls.length
    const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(true)
    await minutes(3)
    expect(api.edgeNodes).toHaveBeenCalledTimes(calls)
    hidden.mockReturnValue(false)
    await minutes(1)
    expect(api.edgeNodes).toHaveBeenCalledTimes(calls + 1)
    wrapper.unmount()
    await minutes(3)
    expect(api.edgeNodes).toHaveBeenCalledTimes(calls + 1)
    hidden.mockRestore()
  })
})

describe('运维页的接口成功率', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
    api.edgeNodes.mockResolvedValue({ list: [] })
  })
  const kpi = async (list: unknown[]) => {
    api.interfaces.mockResolvedValueOnce({ list })
    const wrapper = await mountView()
    return wrapper.getComponent(OpsOverview).props('items').find((item) => item.key === 'api')
  }

  it('只平均有真实调用记录的接口，没有记录的不当成 100% 或 0%', async () => {
    expect(await kpi([
      { id: 'IF-DB', name: '数据库', status: 'normal' },
      { id: 'IF-SYS-LOG', name: '日志上报', status: 'degraded', successRate: 90 },
      { id: 'IF-WMS', name: 'WMS', status: 'fault', successRate: 0 },
      { id: 'IF-PSMS', name: 'PSMS', status: 'disabled' },
    ])).toMatchObject({ value: '45.00%', hint: '2 个有调用记录的接口平均' })
  })

  it('一个有记录的都没有时不给数字', async () => {
    expect(await kpi([{ id: 'IF-DB', name: '数据库', status: 'normal' }]))
      .toMatchObject({ value: '—', hint: '暂无调用记录可统计' })
  })
})

describe('运维页维护操作的结果提示', () => {
  const success = vi.spyOn(ElMessage, 'success').mockImplementation(() => ({ close: () => {} }))
  const error = vi.spyOn(ElMessage, 'error').mockImplementation(() => ({ close: () => {} }))

  beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
    api.edgeNodes.mockResolvedValue({ list: [] })
  })

  it.each(['reconnect', 'resyncTime', 'redeliver'])('节点操作 %s 被后端拒绝时显示原因，不提示成功', async (event) => {
    api.maintain.mockRejectedValue(new Error('Demo 模拟功能已关闭'))
    const wrapper = await mountView()
    wrapper.getComponent(EdgeNodeDrawer).vm.$emit(event, { id: 'EDGE-02' })
    await flushPromises()
    expect(error).toHaveBeenCalledWith('Demo 模拟功能已关闭')
    expect(success).not.toHaveBeenCalled()
  })

  it('设备重连失败显示原因；成功时才提示成功', async () => {
    api.reconnectDevice.mockRejectedValueOnce(new Error('生产只读监视模式')).mockResolvedValueOnce({})
    const wrapper = await mountView()
    const panel = wrapper.getComponent(DeviceHealthPanel)
    panel.vm.$emit('reconnect', { id: 'CAM-01' })
    await flushPromises()
    expect(error).toHaveBeenCalledWith('生产只读监视模式')
    expect(success).not.toHaveBeenCalled()

    panel.vm.$emit('reconnect', { id: 'CAM-01' })
    await flushPromises()
    expect(success).toHaveBeenCalledTimes(1)
  })
})
