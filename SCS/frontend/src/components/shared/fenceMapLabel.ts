import { PLAN_RATIO, toPlanView } from '@/adapters/sitePlan'
import type { FencePoint, FenceRecord } from '@/types/fence'

/** 地图上用的短名称。四个围栏里有三个挨在一起，全称会叠成一团。 */
const SHORT_NAMES: Record<string, string> = {
  'FENCE-REBAR-HANDOVER': '07 跨交接区',
  'FENCE-TIPPER-ZONE': '翻箱卸料',
  'FENCE-SILO-LOADING': '筒仓库底散装',
  'FENCE-EAST-GATE': '东大门·汽车衡',
}

export function fenceMapLabel(fence: Pick<FenceRecord, 'id' | 'name'>): string {
  return SHORT_NAMES[fence.id] ?? fence.name
}

export interface FenceLabelAnchor {
  /** 相对平面图宽度的百分比。 */
  x: number
  /** 相对平面图高度的百分比。 */
  y: number
  align: 'start' | 'end'
  /** 名称放在轮廓外接框的下沿外、上沿外还是左侧。 */
  side: 'below' | 'above' | 'left'
}

/** 名称放哪一侧。默认放下沿外；这四个围栏里有两个下面没有空地，单独指定（东大门那个放在左侧偏上，避开停车场）。 */
const SIDES: Record<string, FenceLabelAnchor['side']> = {
  'FENCE-SILO-LOADING': 'above',
  'FENCE-EAST-GATE': 'left',
}

/**
 * 名称的落点。规则与 SCS/tools/cad/build_site_plan.py 的 fence_label_items 相同，
 * 那边按同一套规则自检名称之间、名称和底图标注之间不压盖，改这里要同步改。
 */
export function fenceLabelAnchor(fence: Pick<FenceRecord, 'id' | 'polygon'>): FenceLabelAnchor | null {
  const points: FencePoint[] = fence.polygon.map((point) => {
    const [x, y] = toPlanView(point.x, point.y)
    return { x, y }
  })
  if (points.length < 3) return null
  const xs = points.map((point) => point.x)
  const ys = points.map((point) => point.y)
  const left = Math.min(...xs)
  const right = Math.max(...xs)
  const top = Math.min(...ys)
  const bottom = Math.max(...ys)
  const side = SIDES[fence.id] ?? 'below'
  // 视图纵向 1 个单位等于平面图高度的 PLAN_RATIO%；留三位小数，免得样式里拖着一串浮点尾数
  const percent = (y: number) => Math.round(y * PLAN_RATIO * 1000) / 1000
  if (side === 'above') return { x: left + 0.25, y: percent(top), align: 'start', side }
  if (side === 'left') return { x: left, y: percent(top + (bottom - top) * 0.25), align: 'end', side }
  // 偏东的围栏右对齐，免得名称伸出平面图
  const east = (left + right) / 2 > 70
  return { x: east ? right : left + 0.25, y: percent(bottom), align: east ? 'end' : 'start', side }
}
