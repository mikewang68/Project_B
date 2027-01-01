import test from 'node:test'
import assert from 'node:assert/strict'
import {
  BRIDGE_CRANE_BOUNDS,
  GANTRY_ANTI_COLLISION,
  MECH_BRIDGE_SCALE,
  SCENE_Z_LAYERS,
  SILO_OVERLAY_RADII,
  clampBridgeCranePose,
  clampGantryPose,
  clampTipperPose,
  computeSiteVehicleElevation,
  filletRoutePoints,
  verifyZLayerSeparation,
} from '../src/twin3d/sceneGeometryGuard.ts'
import { SITE_LAYOUT_V4 } from '../src/twin3d/siteLayoutV4.ts'
import { BLUE_FLYASH_ROUTE_POINTS, YELLOW_STEEL_ROUTE_POINTS } from '../src/twin3d/vehicleRoutes.ts'

test('1. 全站垂直 Z 分层梯度无共面冲突（任意相邻层净差 >= 0.025m 防 Z-fighting）', () => {
  const res = verifyZLayerSeparation(0.025)
  assert.equal(res.ok, true, `Z-layer conflicts: ${res.conflicts.join('; ')}`)
  assert.ok(SCENE_Z_LAYERS.CAD_VECTOR_OVERLAY > SCENE_Z_LAYERS.TRANSFER_APRON)
  assert.ok(SCENE_Z_LAYERS.ROUTE_GUIDE_YELLOW > SCENE_Z_LAYERS.ROUTE_GUIDE_BLUE)
  assert.ok(SCENE_Z_LAYERS.FENCE_BASE > SCENE_Z_LAYERS.RAIL_TOP)
})

test('2. 车辆路面高程连续贴合（沥青 -0.14m、汽车衡 -0.04m、钢筋库内 +0.06m、筒仓底座 0.0m）', () => {
  const wbIn = SITE_LAYOUT_V4.weighbridges[1]
  const silo09 = SITE_LAYOUT_V4.ash.silos[8]
  assert.equal(computeSiteVehicleElevation(4200, 1619.5, 'flatbed'), -0.14)
  assert.equal(computeSiteVehicleElevation(wbIn.cadX, wbIn.cadY, 'flatbed'), -0.04)
  assert.equal(computeSiteVehicleElevation(wbIn.cadX, wbIn.cadY, 'tanker'), -0.04)
  assert.equal(computeSiteVehicleElevation(3750, 1725.0, 'flatbed'), 0.06)
  assert.equal(computeSiteVehicleElevation(silo09.cadX, silo09.cadY, 'tanker'), 0.0)
  // 库门引坡平滑过渡不跳变
  const rampZ = computeSiteVehicleElevation(SITE_LAYOUT_V4.rebar.warehouse.minX - 4.5, 1725.0, 'flatbed')
  assert.ok(rampZ > -0.14 && rampZ < 0.06)
})

test('3. 门吊同轨顺序防撞与轨道边界钳位（遵守最小中心距 >= 22m / 净距 >= 6m）', () => {
  const peers = { 'CR-01': 3560.57, 'CR-02': 3737.06, 'CR-03': 3936.05 }
  // 企图将 CR-02 撞向 CR-01
  const westClamped = clampGantryPose(
    'CR-02',
    { gantryX: 3565, gantryY: 1648.045, trolleyOffset: 0, hoistHeight: 14 },
    peers,
  )
  assert.ok(
    westClamped.gantryX >= peers['CR-01'] + GANTRY_ANTI_COLLISION.MIN_CENTER_SPACING_M,
    `CR-02 (${westClamped.gantryX}) breached anti-collision margin with CR-01`,
  )

  // 企图将 CR-02 撞向 CR-03 且吊具穿地坪
  const eastClamped = clampGantryPose(
    'CR-02',
    { gantryX: 3930, gantryY: 1648.045, trolleyOffset: 40, hoistHeight: -2 },
    peers,
  )
  assert.ok(eastClamped.gantryX <= peers['CR-03'] - GANTRY_ANTI_COLLISION.MIN_CENTER_SPACING_M)
  assert.ok(eastClamped.hoistHeight >= 1.35)
  assert.ok(eastClamped.trolleyOffset <= 21.5)
})

test('4. 室内桥吊防穿柱/防穿墙钳位与机电库 16.5m 跨度比例校准', () => {
  const clamped = clampBridgeCranePose('BC-07', {
    cadX: 3751.737,
    bridgeY: 1650.0,
    trolleyOffsetX: 16.0,
    hoistHeight: 0.1,
  })
  assert.equal(clamped.bridgeY, BRIDGE_CRANE_BOUNDS.MIN_Y)
  assert.equal(clamped.trolleyOffsetX, BRIDGE_CRANE_BOUNDS.MAX_TROLLEY_OFFSET_X)
  assert.equal(clamped.hoistHeight, BRIDGE_CRANE_BOUNDS.MIN_HOIST_Z)
  assert.ok(MECH_BRIDGE_SCALE > 0.55 && MECH_BRIDGE_SCALE < 0.6)
})

test('5. 翻箱机东西轨边界与 0°~90° 倾翻上限钳位 + 筒仓覆盖层相邻净距无擦碰', () => {
  const c2 = SITE_LAYOUT_V4.ash.unloadingComplexes[1]
  const tp = clampTipperPose('TIPPER-02', { cadX: 3800, cadY: 1523.85, tiltDeg: 110 })
  assert.equal(tp.cadX, c2.tipperRailMinX)
  assert.equal(tp.tiltDeg, 90)

  // 相邻筒仓中心距 14.0m，覆盖层外径 2 * 6.26 = 12.52m，净距 >= 1.4m
  assert.ok(14.0 - SILO_OVERLAY_RADII.CAP_RADIUS_M * 2 >= 1.4)
  assert.ok(14.0 - SILO_OVERLAY_RADII.SELECT_RING_RADIUS_M * 2 >= 0.8)
})

test('6. 黄/蓝单向环线已圆角平滑且保留汽车衡切线过渡（不斜切停车位）', () => {
  assert.ok(YELLOW_STEEL_ROUTE_POINTS.length > 30)
  assert.ok(BLUE_FLYASH_ROUTE_POINTS.length > 35)
  const rounded = filletRoutePoints(
    [
      [0, 0],
      [20, 0],
      [20, 20],
    ],
    6,
    4,
  )
  assert.ok(rounded.length >= 6)
  // 180° 折返倒车折点应被完整保留
  const rev = filletRoutePoints(
    [
      [0, 0],
      [0, 15],
      [0, 0],
    ],
    6,
    4,
  )
  assert.deepEqual(rev[1], [0, 15])
})
