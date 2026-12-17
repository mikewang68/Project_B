/**
 * 站场二维底图。由 SCS/tools/cad/build_site_plan.py 按《给大连大.dwg》生成，不要手改。
 *
 * 坐标是等比视图坐标：横向 0~100，纵向 0~viewHeight，横纵同一个比例，上北下南。
 * 接口下发的百分比坐标要经 adapters/sitePlan.ts 的 toPlanView 换算后才能画上来。
 */
export type PlanPoint = [number, number]

/** 视图坐标下的矩形：左、上、右、下。 */
export type PlanRect = [number, number, number, number]

/**
 * 标注分三级，按平面图的宽度逐级收起（断点见 styles/site-plan.scss）：
 * key 在窄卡片上也显示，major 中等以上，minor 只在大图上显示。
 */
export type PlanLabelLevel = 'key' | 'major' | 'minor'

export interface PlanLabel {
  text: string
  /** 视图坐标下的落点。 */
  x: number
  y: number
  level: PlanLabelLevel
  /** 落点对齐文字的哪一端。 */
  align: 'start' | 'middle' | 'end'
}

/** 业务百分比。股道仅有中心线，带孔的面不能展平为单环围栏。 */
export interface CadRisk {
  id: string
  name: string
  category: string
  note: string
  aliases: string[]
  partsPct: PlanPoint[][]
  holesPct: PlanPoint[][]
  fenceId?: string
}

export interface SitePlan {
  risks: CadRisk[]
  annexes: { id: string; kind: 'yard' | 'canopy'; polygon: PlanPoint[] }[]
  parkingPoints: PlanPoint[]
  coordinateVersion: string
  drawing: string
  /** 站场窗口的米制范围（CAD-ZSB 局部坐标）。横向 1 个视图单位 = (x_max - x_min) / 100 米。 */
  window: { x_min: number; y_min: number; x_max: number; y_max: number }
  /** 视图高度：宽为 100 时的高。 */
  viewHeight: number
  /** 分区沿用接口 0~100 的百分比坐标，分块独立闭合。 */
  areas: { code: string; name: string; legacyName: string | null; legacyCode: string | null; partsPct: PlanPoint[][] }[]
  /** 站界。 */
  shell: PlanPoint[]
  buildings: { id: string; name: string; category: string; planned: boolean; polygon: PlanPoint[] }[]
  /** 钢筋仓库不在 buildings 里：外墙加 13 跨的分隔线。 */
  warehouse: { id: string; name: string; rect: PlanRect; bayLines: number[] }
  greenbelts: PlanPoint[][]
  /** 道路中心线，width 是视图单位下的路宽。 */
  roads: { width: number; points: PlanPoint[] }[]
  curbs: PlanPoint[][]
  /** 铁路股道。 */
  rails: { id: string; label: string; points: PlanPoint[] }[]
  /** 门吊轨道，每组两根。 */
  craneRunways: { label: string; lines: PlanPoint[][] }[]
  /** 门吊停留位置：跨过轨道的一条短线。 */
  gantries: { id: string; name: string; points: PlanPoint[] }[]
  siloModules: { id: string; name: string; material: string; rect: PlanRect }[]
  silos: { id: string; code: string; x: number; y: number; r: number }[]
  /** 翻箱卸料室和室外的翻箱机轨道条带。 */
  tipperRooms: { id: string; name: string; rect: PlanRect; rail: PlanRect }[]
  weighbridges: { id: string; name: string; polygon: PlanPoint[] }[]
  labels: PlanLabel[]
}
