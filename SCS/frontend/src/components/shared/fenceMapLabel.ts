import { PLAN_RATIO, toPlanView } from '@/adapters/sitePlan'
import type { FencePoint, FenceRecord } from '@/types/fence'

/** 地图上用的短名称。全厂多块围栏彼此相邻，全称会叠成一团。 */
const SHORT_NAMES: Record<string, string> = {
  'FENCE-REBAR-HANDOVER': '07 跨交接区',
  'FENCE-REBAR-CRANE-ZONE': '钢材门吊跨区',
  'FENCE-REBAR-BAY-07': '07 跨桥吊',
  'FENCE-SUB-35KV': '35/10kV 变电所',
  'FENCE-CRANE-SUB': '门吊变电所',
  'FENCE-BOX-SUB-01': '1# 箱变',
  'FENCE-BOX-SUB-02': '2# 箱变',
  'FENCE-BOX-SUB-03': '3# 箱变',
  'FENCE-RAIL-SCALE': '铁路轨道衡',
  'FENCE-MAINT-SHOP': '维修间',
  'FENCE-TIPPER-ZONE': '1# 翻箱',
  'FENCE-TIPPER-02': '2# 翻箱',
  'FENCE-TIPPER-03': '3# 翻箱',
  'FENCE-TIPPER-04': '4# 翻箱',
  'FENCE-BULK-CRANE-ZONE': '散料门吊跨区',
  'FENCE-SILO-LOADING': '水泥筒仓',
  'FENCE-FLY-ASH-SILO': '粉煤灰筒仓',
  'FENCE-TIRE-CRANE': '轮胎起重机区',
  'FENCE-REBAR-PROC': '钢筋加工区',
  'FENCE-OPEN-STORAGE': '露天堆放区',
  'FENCE-EAST-GATE': '东大门·汽车衡',
  'FENCE-TRACK-H1': '货1股道侵限',
  'FENCE-TRACK-H2': '货2股道侵限',
  'FENCE-TRACK-H3': '货3股道侵限',
  'FENCE-TRACK-H4': '货4股道侵限',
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

/** 名称放哪一侧。默认放下沿外；相邻围栏错开上下/左右，避免在 100% 全图下压盖。 */
const SIDES: Record<string, FenceLabelAnchor['side']> = {
  'FENCE-SILO-LOADING': 'above',
  'FENCE-FLY-ASH-SILO': 'above',
  'FENCE-TIPPER-02': 'above',
  'FENCE-TIPPER-04': 'above',
  'FENCE-SUB-35KV': 'above',
  'FENCE-CRANE-SUB': 'above',
  'FENCE-BOX-SUB-01': 'above',
  'FENCE-BOX-SUB-02': 'above',
  'FENCE-BOX-SUB-03': 'above',
  'FENCE-RAIL-SCALE': 'above',
  'FENCE-MAINT-SHOP': 'above',
  'FENCE-REBAR-BAY-07': 'above',
  'FENCE-REBAR-PROC': 'above',
  'FENCE-OPEN-STORAGE': 'above',
  'FENCE-TIRE-CRANE': 'above',
  'FENCE-EAST-GATE': 'left',
  'FENCE-TRACK-H2': 'above',
  'FENCE-TRACK-H4': 'above',
}

/** 同侧相邻围栏显式拉开对齐端（如水泥筒仓靠左、粉煤灰筒仓靠右、散料门吊跨区靠左避开 1#~4# 翻箱）。 */
const ALIGN_OVERRIDES: Record<string, FenceLabelAnchor['align']> = {
  'FENCE-FLY-ASH-SILO': 'end',
  'FENCE-TIRE-CRANE': 'end',
  'FENCE-TRACK-H2': 'end',
  'FENCE-TRACK-H4': 'end',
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
  const east = (left + right) / 2 > 70
  if (side === 'above') {
    const align = ALIGN_OVERRIDES[fence.id] ?? (east ? 'end' : 'start')
    return { x: align === 'end' ? right : left + 0.25, y: percent(top), align, side }
  }
  if (side === 'left') return { x: left, y: percent(top + (bottom - top) * 0.25), align: 'end', side }
  // 偏东的围栏右对齐，免得名称伸出平面图
  const align = ALIGN_OVERRIDES[fence.id] ?? (east ? 'end' : 'start')
  return { x: align === 'end' ? right : left + 0.25, y: percent(bottom), align, side }
}
