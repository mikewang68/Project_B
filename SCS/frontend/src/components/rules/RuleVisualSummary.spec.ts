import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import RuleVisualSummary from './RuleVisualSummary.vue'
import type { SafetyRule } from '@/types/rule'

const collisionRule: SafetyRule = {
  id: 'RULE-COL-01',
  name: '转运车与翻箱机防碰撞规则',
  category: '设备安全',
  areas: ['龙门吊作业区', '翻箱机区'],
  version: 'v2.1',
  platformVersion: 'v2.1',
  risk: '紧急',
  status: '已生效',
  updatedAt: '2026-12-18',
  owner: '王建国',
  approver: '刘志明',
  effectiveAt: '2026-12-01',
  params: [
    { label: '预警距离', value: '10m' },
    { label: '严重距离', value: '6m', danger: true },
    { label: '紧急停机距离', value: '3m', danger: true },
  ],
  actions: ['现场声光提醒', '减速请求', '紧急停机'],
  highRisk: true,
  relatedModules: ['设备防碰撞'],
  description: '防碰撞阈值判定',
  versions: [],
  edgeNodes: [],
}

describe('RuleVisualSummary', () => {
  it('renders 3-step logic flow, distance threshold ticks, and highlighted CAD scope zones', () => {
    const wrapper = mount(RuleVisualSummary, {
      props: { rule: collisionRule },
      global: { stubs: { SitePlanLayer: true } },
    })

    expect(wrapper.text()).toContain('触发逻辑图谱')
    expect(wrapper.text()).toContain('现场声光提醒')
    expect(wrapper.findAll('.rule-threshold-tick')).toHaveLength(3)
    expect(wrapper.get('[data-zone="AREA-RAIL-STEEL"]').attributes('data-tone')).toBe('high')
    expect(wrapper.get('[data-zone="AREA-TIP-ROOM"]').attributes('data-tone')).toBe('high')
  })

  it('falls back gracefully when a rule has empty areas and params', () => {
    const minimal: SafetyRule = { ...collisionRule, areas: [], params: [], actions: [], risk: '严重', highRisk: false }
    const wrapper = mount(RuleVisualSummary, {
      props: { rule: minimal },
      global: { stubs: { SitePlanLayer: true } },
    })

    expect(wrapper.text()).toContain('全厂通用范围')
    expect(wrapper.text()).toContain('生成告警并进入待确认流程')
  })
})
