import { sitePlan } from '@/generated/sitePlan'

export interface CadZoneMeta {
  code: string
  name: string
  shortName: string
  legacyName: string | null
  polygons: Array<Array<[number, number]>>
  center: { x: number; y: number }
  bounds: { minX: number; maxX: number; minY: number; maxY: number }
}

const SHORT_NAMES: Record<string, string> = {
  'AREA-RAIL-STEEL': '钢材门吊区',
  'AREA-WH-STEEL': '钢筋仓库区',
  'AREA-YARD-OPEN': '露天堆放区',
  'AREA-TIP-ROOM': '翻箱卸料区',
  'AREA-RAIL-BULK': '散料卸车区',
  'AREA-SILO-BULK': '筒仓装料区',
  'AREA-CRANE-TIRE': '轮胎吊区',
  'AREA-ROAD-GATE': '东门道口区',
}

const TEXT_TO_CODES: Array<{ keywords: string[]; codes: string[] }> = [
  { keywords: ['全部区域', '全厂', '全站'], codes: sitePlan.areas.map((a) => a.code) },
  { keywords: ['装卸区a', '钢筋库', '钢筋仓库', '室内储装', 'areawhsteel', 'loadingareaa'], codes: ['AREA-WH-STEEL'] },
  { keywords: ['装卸区b', '筒仓', '水泥仓', '粉煤灰', '罐车', '箱区b', 'areasilobulk', 'loadingareab'], codes: ['AREA-SILO-BULK'] },
  { keywords: ['龙门吊', '钢材铁路', '钢材门吊', '铁路装卸线b', '铁路线b', 'arearailsteel', 'gantrycranearea'], codes: ['AREA-RAIL-STEEL'] },
  { keywords: ['翻箱', 'areatiproom', 'containertipperarea'], codes: ['AREA-TIP-ROOM'] },
  { keywords: ['散料铁路', '散料卸车', '集装箱卸车', 'arearailbulk'], codes: ['AREA-RAIL-BULK'] },
  { keywords: ['轮胎吊', '轮胎式起重机', '轮胎起重机', 'areacranetire'], codes: ['AREA-CRANE-TIRE'] },
  { keywords: ['露天', '堆放', '堆场', '加工', '临时施工', '维修通道', '维修间', 'areayardopen', 'temporaryworkarea'], codes: ['AREA-YARD-OPEN'] },
  { keywords: ['东门', '大门', '出入口', '地磅', '汽车衡', '停车', '车辆通道', '箱区通道', 'arearoadgate'], codes: ['AREA-ROAD-GATE'] },
]

function normalize(value: string): string {
  return value.normalize('NFKC').toLowerCase().replace(/[\s·_/-]+/g, '')
}

function computeZoneBounds(partsPct: number[][][]) {
  let minX = 100
  let maxX = 0
  let minY = 100
  let maxY = 0
  for (const part of partsPct) {
    for (const pt of part) {
      const x = pt[0] ?? 0
      const y = pt[1] ?? 0
      if (x < minX) minX = x
      if (x > maxX) maxX = x
      if (y < minY) minY = y
      if (y > maxY) maxY = y
    }
  }
  return {
    minX,
    maxX,
    minY,
    maxY,
    center: { x: (minX + maxX) / 2, y: (minY + maxY) / 2 },
  }
}

export const CAD_ZONES: CadZoneMeta[] = sitePlan.areas.map((area) => {
  const { minX, maxX, minY, maxY, center } = computeZoneBounds(area.partsPct)
  return {
    code: area.code,
    name: area.name,
    shortName: SHORT_NAMES[area.code] ?? area.name,
    legacyName: area.legacyName ?? null,
    polygons: area.partsPct.map((part) => part.map(([x, y]) => [x ?? 0, y ?? 0] as [number, number])),
    center,
    bounds: { minX, maxX, minY, maxY },
  }
})

const ZONE_MAP = new Map(CAD_ZONES.map((zone) => [zone.code, zone]))

export function getCadZone(code: string): CadZoneMeta | undefined {
  return ZONE_MAP.get(code)
}

/** 将业务区域名称（兼容旧口径如“装卸区 A”“车辆通道”与新 CAD 分区名）解析为 CAD 分区编码列表。 */
export function resolveAreaCodes(label: string | null | undefined): string[] {
  if (!label || !label.trim()) return []
  const raw = label.trim()
  if (ZONE_MAP.has(raw)) return [raw]
  const norm = normalize(raw)
  for (const zone of CAD_ZONES) {
    if (normalize(zone.code) === norm || normalize(zone.name) === norm || normalize(zone.shortName) === norm) {
      return [zone.code]
    }
    if (zone.legacyName && normalize(zone.legacyName) === norm) {
      return [zone.code]
    }
  }
  for (const entry of TEXT_TO_CODES) {
    if (entry.keywords.some((kw) => norm.includes(kw))) {
      return [...entry.codes]
    }
  }
  return []
}

/** 为无精确测绘坐标的运维感知设备，在其所属 CAD 分区内生成稳定且不重叠的示意落点（百分比坐标）。 */
export function areaAnchorPoint(code: string, index: number, total: number): { x: number; y: number } {
  const zone = ZONE_MAP.get(code)
  if (!zone) {
    const col = index % 4
    const row = Math.floor(index / 4)
    return { x: 24 + col * 14, y: 65 + row * 6 }
  }
  const { minX, maxX, minY, maxY } = zone.bounds
  const spanX = Math.max(2, maxX - minX)
  const spanY = Math.max(2, maxY - minY)
  const padX = Math.min(spanX * 0.16, 2.5)
  const padY = Math.min(spanY * 0.18, 2.2)
  const cols = Math.max(1, Math.ceil(Math.sqrt(Math.max(1, total) * (spanX / Math.max(1, spanY)))))
  const rows = Math.max(1, Math.ceil(Math.max(1, total) / cols))
  const col = index % cols
  const row = Math.floor(index / cols)
  const fx = cols === 1 ? 0.5 : col / (cols - 1)
  const fy = rows === 1 ? 0.5 : row / (rows - 1)
  return {
    x: Number((minX + padX + fx * Math.max(0.5, spanX - padX * 2)).toFixed(2)),
    y: Number((minY + padY + fy * Math.max(0.5, spanY - padY * 2)).toFixed(2)),
  }
}
