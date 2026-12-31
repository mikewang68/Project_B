import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import InterfaceMonitor from './InterfaceMonitor.vue'
import type { OpsInterface } from '@/types/operations'

describe('InterfaceMonitor', () => {
  const sample: OpsInterface[] = [
    {
      id: 'IF-DB',
      name: 'openGauss 业务台账数据库',
      state: 'normal',
      latencyMs: 4,
      successRate: 100,
      message: 'openGauss 数据库只读探针正常',
      lastCheck: '2026-12-29T12:00:00+08:00',
      cloudSide: true,
    },
    {
      id: 'IF-SYS-CFG',
      name: 'SYS 分层配置只读同步',
      state: 'degraded',
      latencyMs: null,
      successRate: null,
      message: '等待首次只读配置拉取',
      lastCheck: null,
      cloudSide: true,
    },
    {
      id: 'IF-PSMS',
      name: 'PSMS 工艺只读与许可联锁对接',
      state: 'disabled',
      latencyMs: null,
      successRate: null,
      message: 'PSMS 工艺对接未启用',
      lastCheck: null,
      cloudSide: true,
    },
  ]

  it('renders normal, degraded, and disabled interfaces cleanly without null formatting bugs', () => {
    const wrapper = mount(InterfaceMonitor, {
      props: { list: sample, link: 'online' },
    })

    const rows = wrapper.findAll('.if-row')
    expect(rows).toHaveLength(3)
    expect(rows[0]!.text()).toContain('4ms')
    expect(rows[0]!.text()).toContain('100.00%')
    expect(rows[0]!.text()).toContain('正常')

    expect(rows[1]!.text()).toContain('降级')
    expect(rows[1]!.text()).not.toContain('null')

    expect(rows[2]!.attributes('data-disabled')).toBe('true')
    expect(rows[2]!.text()).toContain('未启用')
    expect(rows[2]!.text()).not.toContain('null')
    expect(rows[2]!.text()).not.toContain('NaN')
  })

  it('显示后端给出的检查时间；没检查过写“尚未检查”，未启用的不写；不再出现编出来的错误数和“刚刚”', () => {
    const wrapper = mount(InterfaceMonitor, { props: { list: sample, link: 'online' } })
    const metrics = wrapper.findAll('.if-row').map((row) => row.findAll('.if-row__metrics > *').map((e) => e.text()))
    expect(metrics).toEqual([
      ['4ms', '100.00%', expect.stringMatching(/^检查于 (2026-)?12-29 12:00:00$/), 'openGauss 数据库只读探针正常'],
      ['—', '—', '尚未检查', '等待首次只读配置拉取'],
      ['—', '—', 'PSMS 工艺对接未启用'],
    ])
    expect(wrapper.text()).not.toMatch(/错误|刚刚/)
  })

  it('keeps disabled interfaces in disabled state even when cloud link is disconnected', () => {
    const wrapper = mount(InterfaceMonitor, {
      props: { list: sample, link: 'disconnected' },
    })

    const rows = wrapper.findAll('.if-row')
    expect(rows[0]!.attributes('data-fault')).toBe('true')
    expect(rows[0]!.text()).toContain('中断')

    expect(rows[2]!.attributes('data-disabled')).toBe('true')
    expect(rows[2]!.attributes('data-fault')).toBe('false')
    expect(rows[2]!.text()).toContain('未启用')
  })

  it('automatically renders IF-AI-PROXY measured telemetry across normal, degraded and disabled states', () => {
    const aiRows: OpsInterface[] = [
      {
        id: 'IF-AI-PROXY',
        name: '平台统一大模型代理（只读辅助）',
        state: 'normal',
        latencyMs: 245,
        successRate: 100,
        message: '大模型代理就绪（Qwen3.8-27B · v8，只读辅助已调用 3 次）',
        lastCheck: '2026-12-31T10:00:00+08:00',
        cloudSide: true,
      },
      {
        id: 'IF-AI-PROXY-DEG',
        name: '平台统一大模型代理（只读辅助）',
        state: 'degraded',
        latencyMs: 90,
        successRate: 50,
        message: 'SYS 同步降级保底（缓存 Qwen3.8-27B · v8）',
        lastCheck: '2026-12-31T10:01:00+08:00',
        cloudSide: true,
      },
      {
        id: 'IF-AI-PROXY-OFF',
        name: '平台统一大模型代理（只读辅助）',
        state: 'disabled',
        latencyMs: null,
        successRate: null,
        message: '平台大模型热同步未启用或未配置 SYS 服务参数',
        lastCheck: null,
        cloudSide: true,
      },
    ]

    const wrapper = mount(InterfaceMonitor, {
      props: { list: aiRows, link: 'online' },
    })

    const rows = wrapper.findAll('.if-row')
    expect(rows).toHaveLength(3)
    expect(rows[0]!.text()).toContain('IF-AI-PROXY')
    expect(rows[0]!.text()).toContain('Qwen3.8-27B · v8')
    expect(rows[0]!.text()).toContain('245ms')
    expect(rows[0]!.text()).toContain('正常')
    expect(rows[1]!.text()).toContain('降级')
    expect(rows[2]!.attributes('data-disabled')).toBe('true')
    expect(rows[2]!.text()).toContain('未启用')
  })
})
