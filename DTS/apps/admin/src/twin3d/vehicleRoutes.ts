import { SITE_LAYOUT_V4 } from './siteLayoutV4'

export interface VehicleRoute {
  id: string
  vehicleId: string
  source: 'surveyed-cad-dxf' | 'simulation-route'
  confidence: 'confirmed' | 'inferred'
  speedMps: number
  dwellMs: number
  points: Array<[number, number]>
}

// Yellow (Steel) & Blue (Fly-Ash) CAD One-Way Loop Waypoints (NO decoupled single railcar routes!)
export const YELLOW_STEEL_ROUTE_POINTS: Array<[number, number]> = [
  [4612.0, 1631.8],
  [4588.0, 1630.5],
  [SITE_LAYOUT_V4.weighbridges[1].cadX, SITE_LAYOUT_V4.weighbridges[1].cadY],
  [4520.0, 1619.5],
  [4120.0, 1619.5],
  [4088.8, 1668.5],
  [3998.5, 1732.0],
  [3966.0, 1747.0],
  [3519.8, 1747.05],
  [3479.5, 1726.0],
  [3486.0, 1725.04],
  [3998.5, 1725.04],
  [4075.9, 1676.85],
  [4120.0, 1613.5],
  [4324.11, 1613.5],
  [4324.11, 1496.8],
  [4496.0, 1496.8],
  [4524.24, 1551.8],
  [SITE_LAYOUT_V4.weighbridges[0].cadX, SITE_LAYOUT_V4.weighbridges[0].cadY],
  [4566.0, 1623.5],
  [4614.0, 1627.4],
]

export const BLUE_FLYASH_ROUTE_POINTS: Array<[number, number]> = [
  [4612.0, 1631.8],
  [4588.0, 1630.5],
  [SITE_LAYOUT_V4.weighbridges[1].cadX, SITE_LAYOUT_V4.weighbridges[1].cadY],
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
  [SITE_LAYOUT_V4.weighbridges[0].cadX, SITE_LAYOUT_V4.weighbridges[0].cadY],
  [4566.0, 1623.5],
  [4614.0, 1627.4],
]

export const VEHICLE_ROUTES: VehicleRoute[] = [
  {
    id: 'ROUTE-TRUCK-FLAT-01',
    vehicleId: 'TRUCK-FLAT-01',
    source: 'surveyed-cad-dxf',
    confidence: 'confirmed',
    speedMps: 7.5,
    dwellMs: 1800,
    points: YELLOW_STEEL_ROUTE_POINTS,
  },
  {
    id: 'ROUTE-TRUCK-TANK-01',
    vehicleId: 'TRUCK-TANK-01',
    source: 'surveyed-cad-dxf',
    confidence: 'confirmed',
    speedMps: 7.0,
    dwellMs: 2000,
    points: BLUE_FLYASH_ROUTE_POINTS,
  },
]
