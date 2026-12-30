import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import DeviceDiagnosticDialog from './DeviceDiagnosticDialog.vue'
import type { BackendEdgeNode, BackendOpsDevice } from '@/api/operations'
import type { OpsDevice } from '@/types/operations'

const api = vi.hoisted(() => ({ devices: vi.fn(), edgeNodes: vi.fn() }))
vi.mock('@/api/operations', () => ({ operationsApi: api }))

/** 列表页上点开时的旧状态：弹窗不应把它当成当前状态。 */
const listed: OpsDevice = { id: 'CAM-05', name: '铁路线 B 枪机', kind: '摄像头', state: 'normal', issue: '', edgeId: 'EDGE-01', area: '装卸区 A' }

function backendDevice(over: Partial<BackendOpsDevice> = {}): BackendOpsDevice {
  return {
    id: 'CAM-05', name: '铁路线 B 枪机', type: '摄像头', category: '视频感知', area: '装卸区 A', edgeNodeId: 'EDGE-01',
    status: 'online', lastSeen: '2026-12-30T10:00:00+08:00', latencyMs: null, health: 98, issue: null, ...over,
  }
}
const node = (over: Partial<BackendEdgeNode> = {}) => ({ id: 'EDGE-01', status: 'ONLINE', cloudConnected: true, ...over }) as BackendEdgeNode

function answer(devices: BackendOpsDevice[], nodes: BackendEdgeNode[] = [node()]): void {
  api.devices.mockResolvedValue({ list: devices })
  api.edgeNodes.mockResolvedValue({ list: nodes })
}

function open(props: { device?: OpsDevice; simulatorEnabled?: boolean } = {}) {
  return mount(DeviceDiagnosticDialog, {
    props: { modelValue: true, device: listed, simulatorEnabled: false, ...props },
    global: {
      directives: { permission: () => {} },
      stubs: {
        ElDialog: { template: '<div><slot name="header" /><slot /><slot name="footer" /></div>' },
        RouterLink: { template: '<a><slot /></a>' },
      },
    },
  })
}
type Wrapper = ReturnType<typeof open>
const facts = (wrapper: Wrapper) => Object.fromEntries(
  wrapper.findAll('.diag-facts > div').map((row) => [row.get('dt').text(), row.get('dd').text()]),
)
const button = (wrapper: Wrapper, text: string) => wrapper.findAll('button').find((b) => b.text() === text)

describe('设备诊断弹窗', () => {
  beforeEach(() => {
    vi.useFakeTimers({ toFake: ['Date', 'setTimeout'] })
    vi.setSystemTime(new Date('2026-12-30T10:05:30+08:00'))
    vi.resetAllMocks()
  })
  afterEach(() => vi.useRealTimers())

  it('故障设备如实显示故障，等多久都不会变成“已恢复”', async () => {
    answer([backendDevice({ status: 'fault', issue: '摄像头视频采集异常（只读监视）' })])
    const wrapper = open()
    await flushPromises()
    await vi.advanceTimersByTimeAsync(10_000)

    expect(wrapper.get('.ops-badge').attributes('data-state')).toBe('fault')
    expect(facts(wrapper)).toEqual({
      设备状态: '故障摄像头视频采集异常（只读监视）',
      最近更新: '12-30 10:00:00（5 分 30 秒前）',
      边缘节点: 'EDGE-01 · 云端连接正常',
    })
    expect(wrapper.text()).not.toMatch(/供电正常|备用通道|重新接入|数据流恢复|98/)
  })

  it('以重新读到的状态为准，不用列表里的旧状态；离线设备没有说明时也不显示“正常”', async () => {
    answer([backendDevice({ status: 'offline', issue: null })])
    const wrapper = open()
    await flushPromises()
    expect(facts(wrapper).设备状态).toBe('离线')
  })

  it('没有数据就说没有：从未上报、未关联节点；延迟只在有值时显示', async () => {
    answer([backendDevice({ lastSeen: null, edgeNodeId: 'PLATFORM' })])
    const wrapper = open()
    await flushPromises()
    expect(facts(wrapper)).toEqual({ 设备状态: '正常', 最近更新: '未上报', 边缘节点: '未关联边缘节点' })
    expect(wrapper.text()).not.toContain('PLATFORM')

    answer([backendDevice({ latencyMs: 57 })])
    await button(wrapper, '重新读取')!.trigger('click')
    await flushPromises()
    expect(facts(wrapper).通信延迟).toBe('57ms')
  })

  it.each([
    ['云端断开', [node({ cloudConnected: false })], 'EDGE-01 · 云端连接中断'],
    ['节点离线', [node({ status: 'OFFLINE' })], 'EDGE-01 · 云端连接中断'],
    ['台账没有该节点', [], 'EDGE-01 · 节点台账中没有记录'],
  ])('边缘节点：%s', async (_name, nodes, expected) => {
    answer([backendDevice()], nodes)
    const wrapper = open()
    await flushPromises()
    expect(facts(wrapper).边缘节点).toBe(expected)
  })

  it('只有节点状态读取失败时，设备状态照常显示', async () => {
    answer([backendDevice()])
    api.edgeNodes.mockRejectedValue(new Error('超时'))
    const wrapper = open()
    await flushPromises()
    expect(facts(wrapper)).toMatchObject({ 设备状态: '正常', 边缘节点: 'EDGE-01 · 连接状态读取失败' })
  })

  it('读取失败时报错且不给出任何状态，重新读取后恢复', async () => {
    answer([backendDevice()])
    api.devices.mockRejectedValueOnce(new Error('服务暂不可用'))
    const wrapper = open()
    await flushPromises()
    expect(wrapper.get('[role="alert"]').text()).toBe('读取设备状态失败：服务暂不可用')
    expect(wrapper.find('.diag-facts').exists()).toBe(false)
    expect(wrapper.find('.ops-badge').exists()).toBe(false)

    await button(wrapper, '重新读取')!.trigger('click')
    await flushPromises()
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
    expect(facts(wrapper).设备状态).toBe('正常')
  })

  it('台账里已经没有该设备时说明原因', async () => {
    answer([backendDevice({ id: 'CAM-99' })])
    const wrapper = open()
    await flushPromises()
    expect(wrapper.get('[role="alert"]').text()).toContain('设备台账中没有该设备')
  })

  it('换看另一台设备时，丢弃上一台迟到的结果', async () => {
    let finishFirst!: (value: unknown) => void
    answer([backendDevice({ id: 'CAM-06', status: 'degraded' })])
    api.devices.mockReturnValueOnce(new Promise((resolve) => { finishFirst = resolve }))
    const wrapper = open()
    await wrapper.setProps({ modelValue: false })
    await wrapper.setProps({ modelValue: true, device: { ...listed, id: 'CAM-06' } })
    await flushPromises()
    finishFirst({ list: [backendDevice({ status: 'fault' })] })
    await flushPromises()
    expect(facts(wrapper).设备状态).toBe('降级')
  })

  it('“重新连接设备”只在模拟开启且读到状态后可用', async () => {
    answer([backendDevice({ status: 'offline' })])
    const live = open()
    await flushPromises()
    expect(button(live, '重新连接设备')).toBeUndefined()

    const demo = open({ simulatorEnabled: true })
    expect(button(demo, '重新连接设备')!.attributes('disabled')).toBeDefined()
    await flushPromises()
    await button(demo, '重新连接设备')!.trigger('click')
    expect(demo.emitted('reconnect')?.[0]?.[0]).toMatchObject({ id: 'CAM-05', state: 'offline' })
    expect(demo.emitted('update:modelValue')?.[0]).toEqual([false])
  })
})
