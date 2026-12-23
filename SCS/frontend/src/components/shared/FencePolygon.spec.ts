import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import { PLAN_METRES_PER_UNIT } from '@/adapters/sitePlan'
import { sitePlan } from '@/generated/sitePlan'
import type { FencePoint } from '@/types/fence'
import FencePolygon from './FencePolygon.vue'

const square: FencePoint[] = [{ x: 40, y: 40 }, { x: 50, y: 40 }, { x: 50, y: 50 }, { x: 40, y: 50 }]

function render(points: FencePoint[], extra: { bufferDistance?: number } = {}) {
  return mount(FencePolygon, {
    props: { points, tone: 'danger', viewHeight: sitePlan.viewHeight, ...extra },
  })
}

describe('FencePolygon', () => {
  it('draws the buffer as a band whose width is twice the buffer distance in metres', () => {
    // 描边以围栏轮廓为中心，一半落在围栏里被遮罩挖掉，剩下的就是一圈等宽的隔离带。
    const wrapper = render(square, { bufferDistance: 10 })
    const band = wrapper.get('.fence-buffer-zone')
    const strokeWidth = Number(/stroke-width: ([\d.]+)px/.exec(band.attributes('style') ?? '')?.[1])
    expect(strokeWidth).toBeCloseTo(20 / PLAN_METRES_PER_UNIT, 6)
    expect(band.attributes('mask')).toMatch(/^url\(#.+\)$/)
    const outline = `M${wrapper.get('polygon').attributes('points')}Z`
    expect(band.attributes('d')).toBe(outline)
    expect(wrapper.get('mask path').attributes('d')).toBe(outline)
  })

  it('draws no band when the fence has no buffer distance', () => {
    expect(render(square).find('.fence-buffer-zone').exists()).toBe(false)
    expect(render(square, { bufferDistance: 0 }).find('.fence-buffer-zone').exists()).toBe(false)
  })

  it('converts percent points into the true-scale view before drawing', () => {
    const whole = render([{ x: 0, y: 0 }, { x: 100, y: 0 }, { x: 100, y: 100 }, { x: 0, y: 100 }])
    // (0,0)~(100,100) 的围栏铺满整张平面图：右下角落在 (100, viewHeight)，而不是 (100, 100)
    expect(whole.get('polygon').attributes('points'))
      .toBe(`0,0 100,0 100,${sitePlan.viewHeight} 0,${sitePlan.viewHeight}`)
    expect(render(square).get('polygon').attributes('points')).toBe(`40,${(40 * sitePlan.viewHeight) / 100} 50,${(40 * sitePlan.viewHeight) / 100} 50,${(50 * sitePlan.viewHeight) / 100} 40,${(50 * sitePlan.viewHeight) / 100}`)
  })
})
