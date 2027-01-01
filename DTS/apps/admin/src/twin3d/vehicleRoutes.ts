import { SITE_LAYOUT_V4 } from './siteLayoutV4.ts'
import { filletRoutePoints } from './sceneGeometryGuard.ts'

export interface VehicleRoute {
  id: string
  vehicleId: string
  vehicleKind: 'flatbed' | 'tanker'
  source: 'surveyed-cad-dxf' | 'simulation-route'
  confidence: 'confirmed' | 'inferred'
  speedMps: number
  dwellMs: number
  points: Array<[number, number]>
}

const WB_OUT = SITE_LAYOUT_V4.weighbridges[0]
const WB_IN = SITE_LAYOUT_V4.weighbridges[1]

const WB_IN_RAD = ((WB_IN.angleDeg ?? 10.95) * Math.PI) / 180
const WB_IN_EAST_PT: [number, number] = [
  Number((WB_IN.cadX + 14.0 * Math.cos(WB_IN_RAD)).toFixed(2)),
  Number((WB_IN.cadY + 14.0 * Math.sin(WB_IN_RAD)).toFixed(2)),
]
const WB_IN_WEST_PT: [number, number] = [
  Number((WB_IN.cadX - 14.0 * Math.cos(WB_IN_RAD)).toFixed(2)),
  Number((WB_IN.cadY - 14.0 * Math.sin(WB_IN_RAD)).toFixed(2)),
]

const WB_OUT_RAD = ((WB_OUT.angleDeg ?? 59.0) * Math.PI) / 180
const WB_OUT_SW_PT: [number, number] = [
  Number((WB_OUT.cadX - 14.0 * Math.cos(WB_OUT_RAD)).toFixed(2)),
  Number((WB_OUT.cadY - 14.0 * Math.sin(WB_OUT_RAD)).toFixed(2)),
]
const WB_OUT_NE_PT: [number, number] = [
  Number((WB_OUT.cadX + 14.0 * Math.cos(WB_OUT_RAD)).toFixed(2)),
  Number((WB_OUT.cadY + 14.0 * Math.sin(WB_OUT_RAD)).toFixed(2)),
]

// 原始 CAD 单向环线关键控制点（补齐汽车衡进出引坡切线点，杜绝斜切北侧停车场小车位与路牙穿模）
const RAW_YELLOW_STEEL_ROUTE_POINTS: Array<[number, number]> = [
  [4612.0, 1631.8],
  [4588.0, 1630.5],
  WB_IN_EAST_PT,
  [WB_IN.cadX, WB_IN.cadY],
  WB_IN_WEST_PT,
  [4520.0, 1619.5],
  [4120.0, 1619.5],
  [4088.8, 1668.5],
  [3998.5, 1732.0],
  [3966.0, 1747.0],
  [3519.8, 1747.05],
  [3481.5, 1726.8],
  [3486.0, 1725.04],
  [3998.5, 1725.04],
  [4075.9, 1676.85],
  [4120.0, 1613.5],
  [4324.11, 1613.5],
  [4324.11, 1496.8],
  [4496.0, 1496.8],
  [4524.24, 1551.8],
  WB_OUT_SW_PT,
  [WB_OUT.cadX, WB_OUT.cadY],
  WB_OUT_NE_PT,
  [4566.0, 1623.5],
  [4588.0, 1626.8],
  [4614.0, 1627.4],
]

const RAW_BLUE_FLYASH_ROUTE_POINTS: Array<[number, number]> = [
  [4612.0, 1631.8],
  [4588.0, 1630.5],
  WB_IN_EAST_PT,
  [WB_IN.cadX, WB_IN.cadY],
  WB_IN_WEST_PT,
  [4520.0, 1619.5],
  [4120.0, 1619.5],
  [4088.8, 1668.5],
  [3998.5, 1732.0],
  [3966.0, 1747.0],
  [3519.2, 1747.0],
  [3332.0, 1648.0],
  [3324.0, 1635.0],
  [3324.0, 1582.5],
  [SITE_LAYOUT_V4.ash.silos[8].cadX, 1582.5],
  [SITE_LAYOUT_V4.ash.silos[8].cadX, SITE_LAYOUT_V4.ash.silos[8].cadY + 1.65],
  [SITE_LAYOUT_V4.ash.silos[8].cadX, 1582.5],
  [4033.0, 1582.5],
  [4033.0, 1613.5],
  [4324.11, 1613.5],
  [4324.11, 1496.8],
  [4496.0, 1496.8],
  [4524.24, 1551.8],
  WB_OUT_SW_PT,
  [WB_OUT.cadX, WB_OUT.cadY],
  WB_OUT_NE_PT,
  [4566.0, 1623.5],
  [4588.0, 1626.8],
  [4614.0, 1627.4],
]

// 导出已做平滑转弯倒角的连续流线，兼顾视觉引导线与车辆自然转向零穿模
export const YELLOW_STEEL_ROUTE_POINTS: Array<[number, number]> = filletRoutePoints(RAW_YELLOW_STEEL_ROUTE_POINTS, 8.5, 5)
export const BLUE_FLYASH_ROUTE_POINTS: Array<[number, number]> = filletRoutePoints(RAW_BLUE_FLYASH_ROUTE_POINTS, 9.5, 5)

export const VEHICLE_ROUTES: VehicleRoute[] = [
  {
    id: 'ROUTE-TRUCK-FLAT-01',
    vehicleId: 'TRUCK-FLAT-01',
    vehicleKind: 'flatbed',
    source: 'surveyed-cad-dxf',
    confidence: 'confirmed',
    speedMps: 7.5,
    dwellMs: 1800,
    points: YELLOW_STEEL_ROUTE_POINTS,
  },
  {
    id: 'ROUTE-TRUCK-TANK-01',
    vehicleId: 'TRUCK-TANK-01',
    vehicleKind: 'tanker',
    source: 'surveyed-cad-dxf',
    confidence: 'confirmed',
    speedMps: 7.0,
    dwellMs: 2000,
    points: BLUE_FLYASH_ROUTE_POINTS,
  },
]
