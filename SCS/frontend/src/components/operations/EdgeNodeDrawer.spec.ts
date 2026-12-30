import { mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import CacheStatus from './CacheStatus.vue'
import EdgeNodeCard from './EdgeNodeCard.vue'
import EdgeNodeDrawer from './EdgeNodeDrawer.vue'
import { toEdgeNode } from '@/adapters/operations'
import type { BackendEdgeNode } from '@/api/operations'

vi.mock('@/api/operations', () => ({ operationsApi: {} }))

function backendNode(over: Partial<BackendEdgeNode> = {}): BackendEdgeNode {
  return {
    id: 'EDGE-02', name: '边缘节点 · 二号', ip: '10.0.0.2', status: 'ONLINE', cloudConnected: true, autonomyActive: false,
    lastHeartbeat: '2026-12-30T10:00:00+08:00', latencyMs: 31, cpuUsage: 10, memoryUsage: 20, diskUsage: 30,
    queueDepth: 0, cachedEventCount: 0, activeRuleVersion: 'v3.2', expectedRuleVersion: 'v3.3', clockOffsetMs: 28,
    cacheParts: [{ label: '事件缓存', percent: 27 }], ...over,
  } as BackendEdgeNode
}
/** 后端省略空字段后的样子：只剩身份、状态和计数。 */
const silent = { id: 'EDGE-09', name: '边缘节点 · 九号', ip: '10.0.0.9', status: 'ONLINE', cloudConnected: true, autonomyActive: false, queueDepth: 0, cachedEventCount: 0 } as BackendEdgeNode

function mountDrawer(backend: BackendEdgeNode, props: { simulatorEnabled?: boolean; stale?: boolean } = {}) {
  return mount(EdgeNodeDrawer, {
    props: { modelValue: true, node: toEdgeNode(backend), simulatorEnabled: false, ...props },
    global: {
      directives: { permission: () => {} },
      stubs: { ElDrawer: { template: '<div><slot /></div>' }, RouterLink: true, ElIcon: true },
    },
  })
}
const facts = (wrapper: ReturnType<typeof mountDrawer>) => Object.fromEntries(
  wrapper.findAll('.ops-info-grid > div').map((row) => [row.get('dt').text(), row.get('dd').text()]),
)

describe('边缘节点详情', () => {
  beforeEach(() => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date('2026-12-30T10:05:30+08:00'))
  })
  afterEach(() => vi.useRealTimers())

  it.each([
    [null, '未上报'],
    [120, '偏差 120ms · 正常'],
    [2800, '偏差 +2.8s · 异常'],
    [-2800, '偏差 -2.8s · 异常'],
  ])('时间偏差 %s 如实显示为「%s」', (clockOffsetMs, expected) => {
    expect(facts(mountDrawer(backendNode({ clockOffsetMs }))).时间同步).toBe(expected)
  })

  it('最后心跳显示真实时间和距今多久，连着云端也不写“刚刚”', async () => {
    const wrapper = mountDrawer(backendNode({ lastHeartbeat: '2026-11-20T08:00:00+08:00' }))
    expect(facts(wrapper).最后心跳).toBe('11-20 08:00:00（40 天 2 小时前）')
    expect(wrapper.text()).not.toContain('刚刚')

    vi.setSystemTime(new Date('2026-12-30T10:20:00+08:00'))
    await wrapper.setProps({ node: toEdgeNode(backendNode({ lastHeartbeat: '2026-12-30T10:19:50+08:00' })) })
    expect(facts(wrapper).最后心跳).toBe('12-30 10:19:50（10 秒前）')
  })

  it('没有异常记录时不担保“近 24 小时无异常”，有异常时全部列出', () => {
    const clean = mountDrawer(backendNode({ activeRuleVersion: 'v3.3' }))
    expect(facts(clean).当前异常).toBe('台账中没有异常记录')
    expect(clean.text()).not.toContain('24 小时')

    const broken = mountDrawer(backendNode({ status: 'ERROR', cloudConnected: false }))
    expect(facts(broken)).toMatchObject({ 云端连接: '中断', 当前异常: '云连接中断；节点状态异常；规则版本与平台不一致' })
    expect(broken.get('.ops-badge').attributes('data-state')).toBe('fault')
    expect(broken.get('.ops-badge').text()).toBe('异常')
  })

  it('不再展示写死的缓存容量和推算出来的缓存分区', () => {
    const wrapper = mountDrawer(backendNode())
    expect(facts(wrapper)).toMatchObject({ 缓存占用: '30%', 通信延迟: '31ms' })
    expect(wrapper.text()).not.toMatch(/缓存容量|5,000|缓存分区|事件缓存/)
  })

  it('没上报的指标在详情、卡片和缓存列表里都写“未上报”，不显示成正常', () => {
    const drawer = mountDrawer(silent)
    expect(facts(drawer)).toMatchObject({
      'CPU 占用': '未上报', 内存占用: '未上报', 缓存占用: '未上报', 通信延迟: '未上报',
      当前规则版本: '未上报', 平台规则版本: '未上报', 最后心跳: '未上报', 时间同步: '未上报',
    })
    const node = toEdgeNode(silent)
    const card = mount(EdgeNodeCard, { props: { node, link: 'online' } }).text()
    expect(card.match(/未上报/g)).toHaveLength(4)
    expect(card).not.toContain('同步正常')
    const cache = mount(CacheStatus, { props: { nodes: [node] } })
    expect(cache.get('.cache-row__head span').text()).toBe('未上报')
    expect(`${drawer.text()}${card}${cache.text()}`).not.toMatch(/undefined|null|NaN/)
  })

  it('心跳超时在卡片和详情上都提醒，卡片仍按在线显示；心跳正常时不提醒', () => {
    const warning = '心跳已 40 天 2 小时没有更新，在线状态可能不准'
    const overdue = backendNode({ lastHeartbeat: '2026-11-20T08:00:00+08:00' })
    const card = mount(EdgeNodeCard, { props: { node: toEdgeNode(overdue), link: 'online' } })
    expect(card.get('.edge-warning').text()).toBe(warning)
    expect(card.get('.ops-badge').text()).toBe('在线')
    expect(card.attributes('data-state')).toBe('normal')
    expect(mountDrawer(overdue).get('.edge-warning').text()).toBe(warning)

    const fresh = backendNode({ lastHeartbeat: '2026-12-30T10:05:00+08:00' })
    expect(mount(EdgeNodeCard, { props: { node: toEdgeNode(fresh), link: 'online' } }).find('.edge-warning').exists()).toBe(false)
    expect(mountDrawer(fresh).find('.edge-warning').exists()).toBe(false)
  })

  it('最新数据读取失败时提示看到的是旧内容', () => {
    expect(mountDrawer(backendNode()).find('[role="alert"]').exists()).toBe(false)
    expect(mountDrawer(backendNode(), { stale: true }).get('[role="alert"]').text()).toContain('最新数据读取失败')
  })

  it('重连、校时、重下发只在模拟开启时提供，诊断始终可用', () => {
    const labels = (simulatorEnabled: boolean) => mountDrawer(backendNode({ clockOffsetMs: 2800 }), { simulatorEnabled })
      .findAll('.edge-actions button').map((b) => b.text())
    expect(labels(false)).toEqual(['诊断', '查看日志'])
    expect(labels(true)).toEqual(['诊断', '重新连接', '重新同步时间', '重新下发规则', '查看日志'])
  })
})
