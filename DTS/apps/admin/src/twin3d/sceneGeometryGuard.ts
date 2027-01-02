/**
 * DTS 三维场景几何分层与防穿模/防碰撞边界守卫（纯 TS，零 Cesium/Vue 依赖，可直接在 Node 单测）
 *
 * 严格遵循 B项目《场站平面图.dwg》（CAD-ZSB-V1.1 / siteLayoutV4）坐标与工艺防撞约束：
 * 1. 严格垂直 Z 分层梯度（消除 Z=0 共面 Z-fighting）；
 * 2. 统一车辆路面/斜坡/汽车衡/库内通道高程贴地计算（杜绝车轮悬空或穿秤台）；
 * 3. 平滑圆角路线生成（消除 90° 直角急转弯甩尾穿墙/穿车位）；
 * 4. 门吊（CR-01~03 / CR-BULK-01~03）同轨顺序与 15m 预警/6m 停机最小安全间距钳位；
 * 5. 室内桥吊（BC-01~13）跨内防穿柱行程与起升高度边界钳位；
 * 6. 翻箱机（TIPPER-01~08）东西轨行程与倾翻角边界钳位。
 */
import { SITE_LAYOUT_V4 } from './siteLayoutV4.ts'

/** 垂直 Z 分层梯度（单位：米），相邻图层保持 ≥0.03m 净差避免深度缓冲 Z-fighting */
export const SCENE_Z_LAYERS = {
  ASPHALT_ROAD: -0.14,
  WEIGHBRIDGE_DECK: -0.04,
  SITE_SLAB: 0.0,
  WAREHOUSE_ROAD: 0.06,
  TRANSFER_APRON: 0.09,
  CAD_VECTOR_OVERLAY: 0.13,
  ROUTE_GUIDE_BLUE: 0.17,
  ROUTE_GUIDE_YELLOW: 0.21,
  STOCK_ENVELOPE_BASE: 0.24,
  HEALTH_HALO_GROUND: 0.28,
  FOV_CONE: 0.33,
  RAIL_TOP: 0.39,
  FENCE_BASE: 0.43,
  REPLAY_ALERT_RING_BASE: 0.48,
} as const

/** 门吊同轨防撞硬安全距离（对应 S4-SCS 预警 15m / 停机 6m 约束） */
export const GANTRY_ANTI_COLLISION = {
  WARN_DISTANCE_M: 15.0,
  HARD_STOP_DISTANCE_M: 6.0,
  /** 单台 40t/30m 门吊沿 X 向主体结构半宽（含端梁与缓冲器） */
  GANTRY_HALF_WIDTH_M: 8.0,
  /** 相邻门吊中心距安全下限 = 2 * 8m + 6m 净距 = 22m（演示与回放保留 26m 裕度） */
  MIN_CENTER_SPACING_M: 22.0,
} as const

let runtimeGantrySpacing = {
  warnDistanceM: GANTRY_ANTI_COLLISION.WARN_DISTANCE_M as number,
  hardStopDistanceM: GANTRY_ANTI_COLLISION.HARD_STOP_DISTANCE_M as number,
  minCenterSpacingM: GANTRY_ANTI_COLLISION.MIN_CENTER_SPACING_M as number,
}

/** 动态同步 SYS `scs.gantry.minWarningSpacingM` / `scs.gantry.minHardSpacingM`（不破坏既有默认 15m / 6m） */
export function setGantryAntiCollisionSpacing(warnDistanceM: number, hardStopDistanceM: number): {
  warnDistanceM: number
  hardStopDistanceM: number
  minCenterSpacingM: number
} {
  const safeHard = Number.isFinite(hardStopDistanceM) ? clamp(hardStopDistanceM, 1.0, 40.0) : GANTRY_ANTI_COLLISION.HARD_STOP_DISTANCE_M
  const safeWarn = Number.isFinite(warnDistanceM)
    ? clamp(warnDistanceM, safeHard + 0.5, 80.0)
    : Math.max(safeHard + 0.5, GANTRY_ANTI_COLLISION.WARN_DISTANCE_M)
  runtimeGantrySpacing = {
    warnDistanceM: safeWarn,
    hardStopDistanceM: safeHard,
    minCenterSpacingM: 2 * GANTRY_ANTI_COLLISION.GANTRY_HALF_WIDTH_M + safeHard,
  }
  return { ...runtimeGantrySpacing }
}

export function getGantryAntiCollisionSpacing(): {
  warnDistanceM: number
  hardStopDistanceM: number
  minCenterSpacingM: number
} {
  return { ...runtimeGantrySpacing }
}

/** 钢筋库室内桥吊（S=28.5m，轨顶 13.0m）安全行程边界 */
export const BRIDGE_CRANE_BOUNDS = {
  /** 外伸月台最南端允许 Y（不撞门吊北轨 1663.045） */
  MIN_Y: 1665.5,
  /** 钢筋库北墙内侧允许 Y（北墙 maxY=1734.45，留端梁安全裕度） */
  MAX_Y: 1730.8,
  /** 小车相对跨中心最大横移偏移（30m 跨距扣除两侧 H 型钢排架柱与端梁缓冲区） */
  MAX_TROLLEY_OFFSET_X: 10.5,
  /** 吊具最低安全高度（防止穿入地坪） */
  MIN_HOIST_Z: 1.05,
  /** 吊具最高起升高度（低于轨顶 13.0m 下的主梁底缘） */
  MAX_HOIST_Z: 11.4,
} as const

/** 筒仓料位半透明覆盖层半径（筒仓外径 12m → R=6.0m；相邻仓中心距 14m，保持外环间 ≥1.48m 净空防相邻擦碰） */
export const SILO_OVERLAY_RADII = {
  SHELL_RADIUS_M: 6.16,
  CAP_RADIUS_M: 6.26,
  SELECT_RING_RADIUS_M: 6.55,
} as const

/** 机电仓库 50t/16.5m 桥吊相对钢筋库 28.5m 通用桥吊模型的缩放系数 */
export const MECH_BRIDGE_SCALE = Number((16.5 / 28.5).toFixed(4))

function clamp(v: number, lo: number, hi: number): number {
  return Math.max(lo, Math.min(hi, v))
}

function lerp(a: number, b: number, t: number): number {
  return a + (b - a) * t
}

/**
 * 计算场站内车辆（平板挂车 / 散装罐车）在任意 CAD (x, y) 处的真实轮底贴地 Z 高程：
 * - CAD 沥青主干道与环线：-0.14m
 * - 汽车衡斜坡过渡与秤台面：-0.04m
 * - 钢筋仓库内贯通装车通道：+0.06m（含东西口 9m 顺坡）
 * - 40 座筒仓底座净空车道：0.00m（含北侧 14m 过渡坡）
 */
export function computeSiteVehicleElevation(
  x: number,
  y: number,
  kind: 'flatbed' | 'tanker' = 'flatbed',
): number {
  // 1. 汽车衡（WB-TRUCK-01 / WB-TRUCK-02）斜向秤台与引坡
  for (const wb of [SITE_LAYOUT_V4.weighbridges[0], SITE_LAYOUT_V4.weighbridges[1]]) {
    const rad = ((wb.angleDeg ?? 0) * Math.PI) / 180
    const dx = x - wb.cadX
    const dy = y - wb.cadY
    const along = dx * Math.cos(rad) + dy * Math.sin(rad)
    const across = -dx * Math.sin(rad) + dy * Math.cos(rad)
    const halfLen = (wb.lengthM ?? 20.0) / 2
    if (Math.abs(across) <= 4.5 && Math.abs(along) <= halfLen + 8.0) {
      if (Math.abs(along) <= halfLen + 0.2) return SCENE_Z_LAYERS.WEIGHBRIDGE_DECK
      return lerp(
        SCENE_Z_LAYERS.WEIGHBRIDGE_DECK,
        SCENE_Z_LAYERS.ASPHALT_ROAD,
        clamp((Math.abs(along) - halfLen - 0.2) / 7.5, 0, 1),
      )
    }
  }

  // 2. 钢筋库北侧室内贯通车道（+0.06m）与东西门 9m 引坡
  if (kind === 'flatbed') {
    const wh = SITE_LAYOUT_V4.rebar.warehouse
    if (y >= wh.minY && y <= wh.maxY + 4 && x >= wh.minX - 11 && x <= wh.maxX + 11) {
      if (x >= wh.minX && x <= wh.maxX) return SCENE_Z_LAYERS.WAREHOUSE_ROAD
      const distOut = x < wh.minX ? wh.minX - x : x - wh.maxX
      return lerp(SCENE_Z_LAYERS.WAREHOUSE_ROAD, SCENE_Z_LAYERS.ASPHALT_ROAD, clamp(distOut / 9.0, 0, 1))
    }
  }

  // 3. 散料筒仓群底部净空通道（0.00m）与北侧集散道过渡坡
  if (kind === 'tanker') {
    if (x >= 3752 && x <= 4035 && y >= 1550 && y <= 1576) return SCENE_Z_LAYERS.SITE_SLAB
    if (x >= 3740 && x <= 4045 && y > 1576 && y <= 1592) {
      return lerp(SCENE_Z_LAYERS.SITE_SLAB, SCENE_Z_LAYERS.ASPHALT_ROAD, clamp((y - 1576) / 14.0, 0, 1))
    }
  }

  return SCENE_Z_LAYERS.ASPHALT_ROAD
}

/**
 * 将尖锐折线拐角平滑倒圆（二次贝塞尔圆弧），防止重型挂车/罐车 90° 转弯时车身瞬时甩尾穿入路肩、停车位或柱子
 */
export function filletRoutePoints(
  points: ReadonlyArray<[number, number]>,
  radius = 8.5,
  arcSteps = 5,
): Array<[number, number]> {
  if (points.length < 3) return points.map((p) => [p[0], p[1]])
  const out: Array<[number, number]> = [[points[0][0], points[0][1]]]
  for (let i = 1; i < points.length - 1; i++) {
    const [x0, y0] = points[i - 1]
    const [x1, y1] = points[i]
    const [x2, y2] = points[i + 1]
    const d1 = Math.hypot(x1 - x0, y1 - y0)
    const d2 = Math.hypot(x2 - x1, y2 - y1)
    if (d1 < 2.0 || d2 < 2.0) {
      out.push([x1, y1])
      continue
    }
    const u1x = (x0 - x1) / d1
    const u1y = (y0 - y1) / d1
    const u2x = (x2 - x1) / d2
    const u2y = (y2 - y1) / d2
    // 若为近似 180° 往返倒车折点（点积 > 0.85），保留原折点不做圆角
    if (u1x * u2x + u1y * u2y > 0.85) {
      out.push([x1, y1])
      continue
    }
    const cut = Math.min(radius, d1 * 0.4, d2 * 0.4)
    const pStart: [number, number] = [x1 + u1x * cut, y1 + u1y * cut]
    const pEnd: [number, number] = [x1 + u2x * cut, y1 + u2y * cut]
    for (let s = 0; s <= arcSteps; s++) {
      const t = s / arcSteps
      const omt = 1 - t
      out.push([
        omt * omt * pStart[0] + 2 * omt * t * x1 + t * t * pEnd[0],
        omt * omt * pStart[1] + 2 * omt * t * y1 + t * t * pEnd[1],
      ])
    }
  }
  const last = points[points.length - 1]
  out.push([last[0], last[1]])
  return out
}

/**
 * 钳位门吊（钢材线 CR-01~03 / 散料线 CR-BULK-01~03）大车、小车与吊具姿态，
 * 确保大车不出轨道端头、不撞同轨相邻门吊、小车不出主梁悬臂净空、吊具不穿地坪或顶梁。
 */
export function clampGantryPose<T extends { gantryX: number; gantryY: number; trolleyOffset: number; hoistHeight: number }>(
  craneId: string,
  pose: T,
  peerPositionsX?: Readonly<Record<string, number>>,
): T {
  const isBulk = craneId.startsWith('CR-BULK-')
  const runway = isBulk ? SITE_LAYOUT_V4.ash.craneRunway : SITE_LAYOUT_V4.rebar.craneRunway
  const margin = GANTRY_ANTI_COLLISION.GANTRY_HALF_WIDTH_M
  let minX = runway.minX + margin
  let maxX = runway.maxX - margin

  // 同轨顺序防撞：西 -> 东（01 < 02 < 03）
  const order = isBulk ? ['CR-BULK-01', 'CR-BULK-02', 'CR-BULK-03'] : ['CR-01', 'CR-02', 'CR-03']
  const idx = order.indexOf(craneId)
  const minCenterSpacing = runtimeGantrySpacing.minCenterSpacingM
  if (idx >= 0 && peerPositionsX) {
    if (idx > 0) {
      const westX = peerPositionsX[order[idx - 1]]
      if (typeof westX === 'number' && Number.isFinite(westX)) {
        minX = Math.max(minX, westX + minCenterSpacing)
      }
    }
    if (idx < order.length - 1) {
      const eastX = peerPositionsX[order[idx + 1]]
      if (typeof eastX === 'number' && Number.isFinite(eastX)) {
        maxX = Math.min(maxX, eastX - minCenterSpacing)
      }
    }
  }

  const clampedX = minX <= maxX ? clamp(pose.gantryX, minX, maxX) : pose.gantryX
  // 小车沿主梁 Y 偏移范围：跨内 ±15m + 北侧外伸月台悬臂可达 +21m
  const clampedTrolley = clamp(pose.trolleyOffset, -15.5, isBulk ? 15.5 : 21.5)
  const clampedHoist = clamp(pose.hoistHeight, 1.35, runway.girderHeightM - 1.2)

  return {
    ...pose,
    gantryX: clampedX,
    trolleyOffset: clampedTrolley,
    hoistHeight: clampedHoist,
  }
}

/**
 * 钳位钢筋库室内桥吊（BC-01~13）三维姿态，防止撞穿仓库南北墙、排架柱或地坪
 */
export function clampBridgeCranePose<
  T extends { cadX: number; bridgeY: number; trolleyOffsetX: number; hoistHeight: number },
>(craneId: string, pose: T): T {
  if (craneId.startsWith('BC-MECH-')) {
    return {
      ...pose,
      bridgeY: clamp(pose.bridgeY, 1517.0, 1547.5),
      trolleyOffsetX: clamp(pose.trolleyOffsetX, -6.5, 6.5),
      hoistHeight: clamp(pose.hoistHeight, 1.4, 9.2),
    }
  }
  return {
    ...pose,
    bridgeY: clamp(pose.bridgeY, BRIDGE_CRANE_BOUNDS.MIN_Y, BRIDGE_CRANE_BOUNDS.MAX_Y),
    trolleyOffsetX: clamp(
      pose.trolleyOffsetX,
      -BRIDGE_CRANE_BOUNDS.MAX_TROLLEY_OFFSET_X,
      BRIDGE_CRANE_BOUNDS.MAX_TROLLEY_OFFSET_X,
    ),
    hoistHeight: clamp(pose.hoistHeight, BRIDGE_CRANE_BOUNDS.MIN_HOIST_Z, BRIDGE_CRANE_BOUNDS.MAX_HOIST_Z),
  }
}

/**
 * 钳位移动翻箱机（TIPPER-01~08）沿所属东西轨行程与倾翻角度
 */
export function clampTipperPose<T extends { cadX: number; cadY: number; tiltDeg: number }>(
  tipperId: string,
  pose: T,
): T {
  const num = Number.parseInt(tipperId.replace(/\D+/g, ''), 10)
  const modIdx = Number.isFinite(num) && num >= 1 ? (num - 1) % 4 : -1
  const complex = modIdx >= 0 ? SITE_LAYOUT_V4.ash.unloadingComplexes[modIdx] : undefined
  const minX = complex?.tipperRailMinX ?? pose.cadX - 20
  const maxX = complex?.tipperRailMaxX ?? pose.cadX + 20
  return {
    ...pose,
    cadX: clamp(pose.cadX, minX, maxX),
    tiltDeg: clamp(pose.tiltDeg, 0, complex?.maxTiltDeg ?? 90),
  }
}

/**
 * 校验场景全部 Z 分层是否存在共面冲突（用于防回归单元测试）
 */
export function verifyZLayerSeparation(minGapM = 0.025): { ok: boolean; conflicts: string[] } {
  const entries = Object.entries(SCENE_Z_LAYERS).sort((a, b) => a[1] - b[1])
  const conflicts: string[] = []
  for (let i = 1; i < entries.length; i++) {
    const [prevKey, prevZ] = entries[i - 1]
    const [currKey, currZ] = entries[i]
    const gap = currZ - prevZ
    if (gap < minGapM - 1e-9) {
      conflicts.push(`${prevKey}(${prevZ}) vs ${currKey}(${currZ}): gap=${gap.toFixed(4)}m < ${minGapM}m`)
    }
  }
  return { ok: conflicts.length === 0, conflicts }
}
