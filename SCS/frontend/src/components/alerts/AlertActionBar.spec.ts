import { shallowMount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import AlertActionBar from './AlertActionBar.vue'
import type { AlertEvent, AlertStatus } from '@/types/alert'

function linkageButton(status: AlertStatus, overrides: Partial<AlertEvent>, simulatorEnabled: boolean) {
  const alert = { id: 'A', risk: '紧急', status, linkageAvailable: true, linkage: [], ...overrides } as unknown as AlertEvent
  const wrapper = shallowMount(AlertActionBar, {
    props: { alert, simulatorEnabled },
    global: { directives: { permission: () => {} } },
  })
  return wrapper.findAll('button').find((button) => /发起联动|发送声光示警/.test(button.text()))
}

describe('告警操作栏的联动按钮', () => {
  it.each<AlertStatus>(['待确认', '待派单', '处理中'])('%s：未接联动设备的告警，模拟关闭时不提供联动', (status) => {
    expect(linkageButton(status, { soundLightOnly: false }, false)).toBeUndefined()
    expect(linkageButton(status, { soundLightOnly: false }, true)?.text()).toBe('发起联动')
  })

  it.each<AlertStatus>(['待确认', '待派单', '处理中'])('%s：声光告警有真实回执，始终可以发送', (status) => {
    expect(linkageButton(status, { soundLightOnly: true }, false)?.text()).toBe('发送声光示警')
  })

  it('没有联动能力或等级不够的告警不显示', () => {
    expect(linkageButton('待确认', { linkageAvailable: false }, true)).toBeUndefined()
    expect(linkageButton('待确认', { risk: '预警' }, true)).toBeUndefined()
  })
})
