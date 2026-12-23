import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import { PLAN_RATIO } from '@/adapters/sitePlan'
import { sitePlan } from '@/generated/sitePlan'
import SitePlanLayer from './SitePlanLayer.vue'

describe('SitePlanLayer', () => {
  it('draws the site as extracted from the drawing', () => {
    const wrapper = mount(SitePlanLayer)
    expect(wrapper.findAll('.site-plan__yard')).toHaveLength(2)
    expect(wrapper.findAll('.site-plan__canopy')).toHaveLength(1)
    expect(wrapper.findAll('.site-plan__parking circle')).toHaveLength(27)
    expect(wrapper.findAll('.site-plan__building')).toHaveLength(sitePlan.buildings.length)
    expect(wrapper.findAll('.site-plan__road')).toHaveLength(sitePlan.roads.length)
    expect(wrapper.findAll('.site-plan__curb')).toHaveLength(sitePlan.curbs.length)
    expect(wrapper.findAll('.site-plan__rail')).toHaveLength(sitePlan.rails.length)
    expect(wrapper.findAll('.site-plan__silo')).toHaveLength(sitePlan.silos.length)
    expect(wrapper.findAll('.site-plan__room')).toHaveLength(sitePlan.tipperRooms.length)
    expect(wrapper.findAll('.site-plan__weighbridge')).toHaveLength(sitePlan.weighbridges.length)
    expect(wrapper.findAll('.site-plan__bay')).toHaveLength(sitePlan.warehouse.bayLines.length)
  })

  it('labels the real zones and none of the old hand-drawn ones', () => {
    const texts = mount(SitePlanLayer).findAll('.site-plan__label').map((label) => label.text())
    expect(texts).toEqual(expect.arrayContaining(['钢筋仓库', '水泥筒仓', '粉煤灰筒仓', '翻箱卸料室', '东大门', '汽车衡', '铁路轨道衡']))
    expect(texts.join(' ')).not.toMatch(/装卸区 [AB]|龙门吊作业区|临时施工区/)
  })

  it('keeps every shape inside the plan view', () => {
    const wrapper = mount(SitePlanLayer)
    expect(wrapper.get('svg').attributes('viewBox')).toBe(`0 0 100 ${sitePlan.viewHeight}`)
    const xs: number[] = []
    const ys: number[] = []
    for (const node of wrapper.findAll('[points]')) {
      for (const pair of (node.attributes('points') ?? '').split(' ')) {
        const [x, y] = pair.split(',').map(Number) as [number, number]
        xs.push(x)
        ys.push(y)
      }
    }
    expect(Math.min(...xs)).toBeGreaterThanOrEqual(0)
    expect(Math.max(...xs)).toBeLessThanOrEqual(100)
    expect(Math.min(...ys)).toBeGreaterThanOrEqual(0)
    expect(Math.max(...ys)).toBeLessThanOrEqual(sitePlan.viewHeight)
  })

  it('writes every label as HTML text placed by its view coordinate', () => {
    const wrapper = mount(SitePlanLayer)
    const labels = wrapper.findAll('.site-plan__label')
    expect(labels).toHaveLength(sitePlan.labels.length)
    sitePlan.labels.forEach((label, index) => {
      const rendered = labels[index]
      if (!rendered) throw new Error(`第 ${index} 个标注没有渲染`)
      // 视图横向 100 个单位对应平面图的整个宽度，纵向 viewHeight 个单位对应整个高度
      expect((rendered.element as HTMLElement).style.left).toBe(`${label.x}%`)
      expect((rendered.element as HTMLElement).style.top).toBe(`${(label.y * PLAN_RATIO).toFixed(3)}%`)
      expect(rendered.classes()).toContain(`site-plan__label--${label.level}`)
      expect(rendered.classes()).toContain(`is-${label.align}`)
    })
    // 窄卡片上只留 key 一级，所以它必须齐备
    expect(sitePlan.labels.filter((label) => label.level === 'key').map((label) => label.text))
      .toEqual(expect.arrayContaining(['钢筋仓库', '水泥筒仓', '翻箱卸料室']))
  })
})
