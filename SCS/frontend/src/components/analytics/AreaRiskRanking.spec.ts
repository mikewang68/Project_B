import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import AreaRiskRanking from './AreaRiskRanking.vue'

const items = [
  { area: '装卸区 A', total: 5, high: 3, score: 11 },
  { area: '龙门吊作业区', total: 2, high: 1, score: 4 },
  { area: '自定义区域', total: 1, high: 1, score: 3 },
]

describe('AreaRiskRanking with CAD heatmap', () => {
  it('defaults to CAD heatmap mode, drills down from zone or chip, and toggles to ranking list', async () => {
    const wrapper = mount(AreaRiskRanking, {
      props: { items, activeArea: undefined },
      global: { stubs: { SitePlanLayer: true } },
    })

    expect(wrapper.find('.area-heatmap-panel').exists()).toBe(true)
    expect(wrapper.findAll('.area-heatmap-chip')).toHaveLength(3)

    // Clicking a mapped CAD zone polygon drills down to original area label
    await wrapper.get('[data-zone="AREA-WH-STEEL"]').trigger('click')
    expect(wrapper.emitted('drill')?.[0]).toEqual(['装卸区 A'])

    // Clicking an unmapped area chip still drills down cleanly
    await wrapper.findAll('.area-heatmap-chip')[2]!.trigger('click')
    expect(wrapper.emitted('drill')?.[1]).toEqual(['自定义区域'])

    // Toggle to list mode
    await wrapper.findAll('.area-mode-switch button')[1]!.trigger('click')
    expect(wrapper.find('.area-ranking__list').exists()).toBe(true)
    expect(wrapper.findAll('.area-ranking__list li')).toHaveLength(3)
  })
})
