import { describe, expect, it } from 'vitest'
import { sitePlan } from '@/generated/sitePlan'
import { PLAN_METRES_PER_UNIT, PLAN_RATIO, metresToPlan, toPlanView } from './sitePlan'

describe('site plan adapter', () => {
  it('keeps the plan true to scale: one view unit is the same length on both axes', () => {
    const width = sitePlan.window.x_max - sitePlan.window.x_min
    const height = sitePlan.window.y_max - sitePlan.window.y_min
    expect(PLAN_RATIO).toBeCloseTo(width / height, 3)
    expect(sitePlan.viewHeight).toBeCloseTo((100 * height) / width, 3)
    expect(PLAN_METRES_PER_UNIT).toBeCloseTo(width / 100, 6)
  })

  it('maps the percent coordinates the API sends onto the four corners of the plan', () => {
    expect(toPlanView(0, 0)).toEqual([0, 0])
    expect(toPlanView(100, 100)[0]).toBe(100)
    expect(toPlanView(100, 100)[1]).toBeCloseTo(sitePlan.viewHeight, 6)
    // 窗口北边（y=0%）在屏幕上方
    expect(toPlanView(50, 25)[1]).toBeCloseTo(sitePlan.viewHeight / 4, 6)
  })

  it('converts metres to view units', () => {
    expect(metresToPlan(PLAN_METRES_PER_UNIT)).toBeCloseTo(1, 6)
    expect(metresToPlan(0)).toBe(0)
  })
})
