import { sitePlan } from '@/generated/sitePlan'
import type { PlanPoint } from '@/types/sitePlan'

/** 视图横向 100 个单位等于站场窗口的宽度，纵向上一个单位和横向一样长。 */
export const PLAN_METRES_PER_UNIT = (sitePlan.window.x_max - sitePlan.window.x_min) / 100

/** 平面图的宽高比。CSS 按它把平面图等比放进画布。 */
export const PLAN_RATIO = 100 / sitePlan.viewHeight

/** 接口下发的百分比坐标（横纵各 0~100）→ 等比视图坐标。 */
export function toPlanView(x: number, y: number, viewHeight: number = sitePlan.viewHeight): PlanPoint {
  return [x, (y * viewHeight) / 100]
}

/** 米 → 视图单位。 */
export function metresToPlan(metres: number): number {
  return metres / PLAN_METRES_PER_UNIT
}
