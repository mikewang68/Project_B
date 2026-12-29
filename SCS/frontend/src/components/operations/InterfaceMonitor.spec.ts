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
      lastCall: 'openGauss 数据库只读探针正常',
      errorCount: 0,
      cloudSide: true,
    },
    {
      id: 'IF-SYS-CFG',
      name: 'SYS 分层配置只读同步',
      state: 'degraded',
      latencyMs: null,
      successRate: null,
      lastCall: '等待首次只读配置拉取',
      errorCount: 1,
      cloudSide: true,
    },
    {
      id: 'IF-PSMS',
      name: 'PSMS 工艺只读与许可联锁对接',
      state: 'disabled',
      latencyMs: null,
      successRate: null,
      lastCall: 'PSMS 工艺对接未启用',
      errorCount: 0,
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
})
