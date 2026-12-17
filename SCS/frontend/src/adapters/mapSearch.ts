import { fenceMapLabel } from '@/components/shared/fenceMapLabel'
import { sitePlan } from '@/generated/sitePlan'
import type { FencePoint, FenceRecord } from '@/types/fence'
import type { EquipmentPoint, PersonnelPoint } from '@/types/overview'
import type { CadRisk, PlanPoint, PlanRect } from '@/types/sitePlan'
import { isMapPoint } from './overview'
import { PLAN_RATIO } from './sitePlan'

export interface MapTarget {
  key: string
  risk?: CadRisk
  kind: 'area' | 'risk' | 'building' | 'person' | 'equipment' | 'fence'
  id: string
  name: string
  detail: string
  /** 全部点均为地图百分比。多块目标用 points 定位，用 parts 分别描边。 */
  points: FencePoint[]
  parts?: FencePoint[][]
}

const aliases: Record<string, string[]> = {
  'AREA-RAIL-STEEL': ['钢材铁路区', '钢筋铁路', '钢材卸车区', '钢材转接区', '门吊区', '龙门吊区'],
  'AREA-WH-STEEL': ['钢筋库区', '钢筋仓库区', '钢材仓库', '钢材库', '室内仓库', '仓储区'],
  'AREA-YARD-OPEN': ['露天堆场区', '露天堆放区', '堆料场', '钢筋加工区'],
  'AREA-RAIL-BULK': ['散料区', '散料铁路区', '散料铁路卸车区', '散料卸车区', '散料线', '集装箱卸车区'],
  'AREA-TIP-ROOM': ['翻箱区', '翻箱卸料区', '翻箱卸料室', '翻箱工位'],
  'AREA-SILO-BULK': ['筒仓区', '水泥筒仓区', '粉煤灰筒仓区', '水泥仓', '粉煤灰仓', '罐车装车区'],
  'AREA-CRANE-TIRE': ['轮胎吊区', '轮胎式起重机', '轮胎吊作业区', '轮胎起重机', '轮式起重机'],
  'AREA-ROAD-GATE': ['东门', '东大门', '门岗', '大门口', '出入口', '地磅区', '汽车衡', '停车场', '车辆通道'],
}

export const mapAreas: MapTarget[] = sitePlan.areas.map(({ code, name, partsPct, legacyName }) => {
  const parts = partsPct.map(part => part.map(([x, y]) => ({ x, y })))
  return { key: `area:${code}`, kind: 'area', id: code, name, detail: legacyName ? `${code} · ${legacyName}` : code, points: parts.flat(), parts }
})

export const mapRisks: MapTarget[] = sitePlan.risks.map(risk => {
  const parts = risk.partsPct.map(part => part.map(([x, y]) => ({ x, y })))
  return { kind: 'risk', key: `risk:${risk.id}`, id: risk.id, name: risk.name, risk,
    detail: `${risk.category} · ${risk.id} · ${risk.note}`, points: parts.flat(), parts }
})

// 每个字段独立匹配，防止把相邻的姓名、编号拼出一个不存在的命中。
function normalize(value: string): string {
  return value.normalize('NFKC').toLowerCase().replace(/[\s·_-]+/g, '')
}

type Term = string | null | undefined
function indexTarget(target: MapTarget, extra: Term[] = []) {
  const fields = [target.name, target.id, ...extra]
  return { target, fields: fields.map(field => typeof field === 'string' ? normalize(field) : '') }
}

function viewPoint([x, y]: PlanPoint): FencePoint {
  return { x, y: y * PLAN_RATIO }
}

function corners([left, top, right, bottom]: PlanRect): PlanPoint[] {
  return [[left, top], [right, top], [right, bottom], [left, bottom]]
}

function indexPlan() {
  const entries = mapAreas.map((area, i) => {
    const { legacyName, legacyCode } = sitePlan.areas[i]!
    return indexTarget(area, [legacyName, legacyCode, ...(aliases[area.id] ?? [])])
  })
  const mappedLabels = new Set<string>()
  function facility(id: string, name: string, shape: PlanPoint[], extra: string[] = [], lines?: PlanPoint[][]) {
    mappedLabels.add(name)
    const points = shape.map(viewPoint)
    if (!points.length || !points.every(isMapPoint)) return
    const target: MapTarget = { key: `building:${id}`, kind: 'building', id, name, detail: id === name ? 'CAD 标注' : `CAD · ${id}`, points }
    if (lines) target.parts = lines.map(line => line.map(viewPoint))
    const entry = indexTarget(target, extra)
    // 同名的轮胎吊作业区只按分区展示，仍可按 CAD 编号找到建筑本身。
    if (mapAreas.some(area => area.name === name)) entry.fields = [normalize(id)]
    entries.push(entry)
  }

  for (const item of sitePlan.buildings) {
    const name = item.planned ? `${item.name}（缓建）` : item.name
    facility(item.id, name, item.polygon, [item.name])
  }
  for (const item of sitePlan.annexes) {
    const name = item.kind === 'canopy' ? '东大门雨棚' : `${sitePlan.buildings.find(b => b.id === item.id)!.name}场坪`
    facility(`${item.id}-${item.kind}`, name, item.polygon)
  }
  const { warehouse } = sitePlan
  facility(warehouse.id, warehouse.name, corners(warehouse.rect), ['钢筋库'])
  for (const track of sitePlan.rails) facility(track.id, track.label, track.points, [`${track.label}股道`])
  for (const runway of sitePlan.craneRunways) facility(runway.label, runway.label, runway.lines.flat(), [], runway.lines)
  for (const crane of sitePlan.gantries) {
    facility(crane.id, crane.name, crane.points, [crane.name.replace('门吊', '门式起重机'), crane.name.replace('门吊', '龙门吊')])
  }
  for (const module of sitePlan.siloModules) facility(module.id, module.name, corners(module.rect))
  for (const silo of sitePlan.silos) facility(silo.id, `筒仓 ${silo.code}`, [[silo.x, silo.y]], [silo.code])
  for (const room of sitePlan.tipperRooms) {
    facility(room.id, `翻箱卸料室 ${room.name}`, corners(room.rect), [room.name, `翻箱机 ${room.name}`])
  }
  for (const scale of sitePlan.weighbridges) {
    facility(scale.id, scale.name, scale.polygon, [scale.name.replace('汽车衡', '地磅')])
  }
  // 建筑和股道已经有准确轮廓，即使文字为避让而移动，也只保留一次。
  for (const { text, x, y } of sitePlan.labels) {
    if (text === '铁路轨道衡') {
      const railScale = sitePlan.weighbridges.find(item => item.id === 'WB-RAIL-01')!
      facility(text, text, railScale.polygon)
    } else if (!mappedLabels.has(text)) facility(text, text, [[x, y]])
  }
  return entries
}

const planIndex = indexPlan()
const riskIndex = mapRisks.map(target => indexTarget(target, [target.risk!.category, ...target.risk!.aliases]))

export function searchRisks(query: string): MapTarget[] {
  const term = normalize(query)
  return riskIndex.filter(entry => entry.fields.some(field => field.includes(term))).map(entry => entry.target)
}

export function searchMap(query: string, people: PersonnelPoint[], equipment: EquipmentPoint[], fences: FenceRecord[]): MapTarget[] {
  if (!query.trim()) return mapAreas
  const term = normalize(query)
  if (!term) return []
  const hits = new Map<string, { target: MapTarget; score: number }>()
  function match({ target, fields }: ReturnType<typeof indexTarget>) {
    let score = 0
    for (const [i, field] of fields.entries()) {
      if (!field.includes(term)) continue
      // 全等优先于前缀和包含。同档优先展示本名和编号。
      const rank = field === term ? 3 : field.startsWith(term) ? 2 : 1
      score = Math.max(score, rank * 2 + (i < 2 ? 1 : 0))
    }
    if (!score) return
    const previous = hits.get(target.key)
    if (!previous || score > previous.score) hits.set(target.key, { target, score })
  }

  const live = new Map<string, MapTarget>()
  for (const item of equipment) {
    if (!isMapPoint(item) || !item.id?.trim()) continue
    const { id, name, x, y } = item
    const target: MapTarget = { key: `equipment:${id}`, kind: 'equipment', id, name: name || id, detail: id, points: [{ x, y }] }
    live.set(id, target)
    match(indexTarget(target))
  }
  for (const entry of planIndex) {
    // 同编号设备以实时位置为准，仍能通过底图上的 CAD 名称找到它。
    const device = entry.target.kind === 'building' && live.get(entry.target.id)
    match(device ? { target: device, fields: entry.fields } : entry)
  }
  for (const entry of riskIndex) {
    if (['风险', '危险区', '风险参考'].includes(term)) match(indexTarget(entry.target, [term]))
    else match(entry)
  }
  for (const item of people) {
    if (!isMapPoint(item) || !item.id?.trim()) continue
    const { id, name, x, y, jobNo, bracelet, braceletId } = item
    match(indexTarget({ key: `person:${id}`, kind: 'person', id, name: name || id, detail: id, points: [{ x, y }] }, [jobNo, bracelet, braceletId]))
  }
  for (const fence of fences) {
    const { id, name, polygon } = fence
    if (!id?.trim() || !Array.isArray(polygon) || polygon.length < 3 || !polygon.every(isMapPoint)) continue
    match(indexTarget({ key: `fence:${id}`, kind: 'fence', id, name: name || id, detail: id, points: polygon }, [fenceMapLabel(fence)]))
  }
  return [...hits.values()].sort((a, b) => b.score - a.score).map(hit => hit.target)
}
