import type { AlertItem } from '@/stores/alert'
import type { EquipmentDef } from './constants'
import { SITE_LAYOUT_V4 } from './siteLayoutV4'
import { computeSiteVehicleElevation } from './sceneGeometryGuard'
import {
  lerp,
  type InterlockChecklistItem,
  type ProcessControllerHandle,
  type ProcessDemoState,
  type ReplayActorsContext,
  type UnifiedProcessRuntime,
} from './processTypes'
import type { CranePose, SiloLoaderPose, TipperPose } from './models/buildEquipment'
import type { VehiclePose } from './vehicleAnimator'
import type { CameraPresetId } from './cameraPresets'

function clamp01(v: number): number {
  return Math.max(0, Math.min(1, v))
}

function easeInOut(u: number): number {
  const c = clamp01(u)
  return c * c * (3 - 2 * c)
}

function easeOutCubic(u: number): number {
  const c = clamp01(u)
  return 1 - (1 - c) ** 3
}

/** Round sharp polyline corners into smooth circular fillet arcs so heavy trucks steer naturally without 1-frame heading snaps */
function filletPolyline(points: Array<[number, number]>, radius = 9.0, arcSteps = 6): Array<[number, number]> {
  if (points.length < 3) return points
  const out: Array<[number, number]> = [points[0]]
  for (let i = 1; i < points.length - 1; i++) {
    const [x0, y0] = points[i - 1]
    const [x1, y1] = points[i]
    const [x2, y2] = points[i + 1]
    const d1 = Math.hypot(x1 - x0, y1 - y0)
    const d2 = Math.hypot(x2 - x1, y2 - y1)
    if (d1 < 2.0 || d2 < 2.0) {
      out.push(points[i])
      continue
    }
    const u1x = (x0 - x1) / d1
    const u1y = (y0 - y1) / d1
    const u2x = (x2 - x1) / d2
    const u2y = (y2 - y1) / d2
    const cut = Math.min(radius, d1 * 0.42, d2 * 0.42)
    const pStart: [number, number] = [x1 + u1x * cut, y1 + u1y * cut]
    const pEnd: [number, number] = [x1 + u2x * cut, y1 + u2y * cut]
    for (let s = 0; s <= arcSteps; s++) {
      const t = s / arcSteps
      const omt = 1 - t
      // Quadratic Bezier corner rounding through control vertex (x1, y1)
      out.push([
        omt * omt * pStart[0] + 2 * omt * t * x1 + t * t * pEnd[0],
        omt * omt * pStart[1] + 2 * omt * t * y1 + t * t * pEnd[1],
      ])
    }
  }
  out.push(points[points.length - 1])
  return out
}

interface PrecomputedRoute {
  points: Array<[number, number]>
  cumLengths: number[]
  headings: number[]
  totalLength: number
}

function buildPrecomputedRoute(points: Array<[number, number]>, fallbackHeading = 0): PrecomputedRoute {
  const cumLengths: number[] = [0]
  const headings: number[] = []
  let total = 0
  for (let i = 0; i < points.length - 1; i++) {
    const dx = points[i + 1][0] - points[i][0]
    const dy = points[i + 1][1] - points[i][1]
    const d = Math.hypot(dx, dy)
    total += d
    cumLengths.push(total)
    headings.push(d > 0.02 ? (Math.atan2(-dy, dx) * 180) / Math.PI : headings[i - 1] ?? fallbackHeading)
  }
  headings.push(headings[headings.length - 1] ?? fallbackHeading)
  return { points, cumLengths, headings, totalLength: total }
}

function samplePrecomputedRouteAtDist(route: PrecomputedRoute, distM: number, fixedHeadingDeg?: number): VehiclePose {
  const { points, cumLengths, headings, totalLength } = route
  if (points.length === 0) return { cadX: 0, cadY: 0, headingDeg: fixedHeadingDeg ?? 0 }
  if (points.length === 1 || totalLength < 1e-4) {
    return { cadX: points[0][0], cadY: points[0][1], headingDeg: fixedHeadingDeg ?? headings[0] }
  }
  const target = Math.max(0, Math.min(totalLength, distM))
  let lo = 0
  let hi = cumLengths.length - 2
  while (lo < hi) {
    const mid = (lo + hi + 1) >> 1
    if (cumLengths[mid] <= target) lo = mid
    else hi = mid - 1
  }
  const segStart = cumLengths[lo]
  const segLen = cumLengths[lo + 1] - segStart
  const localU = segLen > 1e-5 ? clamp01((target - segStart) / segLen) : 1
  const a = points[lo]
  const b = points[lo + 1]
  // Smoothly blend heading across dense fillet vertices so steering has zero discrete steps
  let h = headings[lo]
  if (fixedHeadingDeg !== undefined) {
    h = fixedHeadingDeg
  } else if (lo + 1 < headings.length - 1 && segLen < 12.0) {
    const dh = ((headings[lo + 1] - h + 540) % 360) - 180
    h += dh * localU
  }
  return {
    cadX: lerp(a[0], b[0], localU),
    cadY: lerp(a[1], b[1], localU),
    headingDeg: h,
  }
}

function computeTankerElevation(x: number, y: number): number {
  return computeSiteVehicleElevation(x, y, 'tanker')
}

interface BulkStep {
  id:
    | 'bulk-1-train-and-crane-drop'
    | 'bulk-2-tipper-rail-and-clamp'
    | 'bulk-3-tip-bellows-belt-silo'
    | 'bulk-4-close-return-rail-crane'
    | 'bulk-5-tanker-weigh-in-and-dock'
    | 'bulk-6-silo-load-and-weigh-out'
  phaseIndex: number
  title: string
  narration: string
  durationMs: number
  camera: CameraPresetId
  craneStatus: EquipmentDef['status']
  tipperStatus: EquipmentDef['status']
  elevatorStatus: EquipmentDef['status']
  loaderStatus: EquipmentDef['status']
  opProgress: [number, number]
  opStatus: 'running' | 'queued' | 'done' | 'warning'
  siloTons: [number, number]
  safetyDistanceM: [number, number]
  interlocks: InterlockChecklistItem[]
  alert?: Omit<AlertItem, 'time' | 'handled'>
}

// V6.2 Default Active Bulk Demo Module: Module 2 Fly-Ash I (`BULK-UNLOAD-02`, Blue Box 12 Silos, `SILO-09` A05)
const COMPLEX2 = SITE_LAYOUT_V4.ash.unloadingComplexes[1]
const BULK_CR02 = SITE_LAYOUT_V4.ash.bulkGantries[1]
const SILO09 = SITE_LAYOUT_V4.ash.silos[8] // SILO-09 (A05, cadX=3816.037, cadY=1568.048, Fly-Ash I)
const TRACK_H2_Y = SITE_LAYOUT_V4.ash.tracks[1].cadY
const WB_IN = SITE_LAYOUT_V4.weighbridges[1]
const WB_OUT = SITE_LAYOUT_V4.weighbridges[0]

const RAIL_TOP_Z = 0.39
const WAGON_PITCH = 14.36
const LOCO_COUPLE_GAP = 17.73

const TIPPER_WAIT_X = COMPLEX2.tipperWaitX ?? 3869.2
const TIPPER_SOUTH_Y = COMPLEX2.tipperSouthY ?? 1523.85
const TIPPER_NORTH_Y = COMPLEX2.tipperNorthY ?? 1529.55
const HOPPER_X = COMPLEX2.hopperCenterX ?? 3851.04
const NORMAL_TILT_DEG = COMPLEX2.normalTiltDeg ?? 75

const ACTIVE_WAGON_X = TIPPER_WAIT_X - 3.26 // 3865.94 -> East slot (+3.26) at 3869.20, West slot (-3.26) at 3862.68 (true 1:1 X70 13.4m deck & 0.46m gap!)

const CR_TRACK_OFFSET = TRACK_H2_Y - BULK_CR02.cadY // -6.50m (over 货2)

const WB_IN_HEADING = 180 - (WB_IN.angleDeg ?? 10.95)
const WB_OUT_HEADING = -(WB_OUT.angleDeg ?? 59.0)

const CR_HOME: CranePose = {
  gantryX: TIPPER_WAIT_X,
  gantryY: BULK_CR02.cadY,
  trolleyOffset: CR_TRACK_OFFSET,
  hoistHeight: 14.5,
  payloadTons: 0,
}

const TIPPER_WAIT: TipperPose = {
  cadX: TIPPER_WAIT_X,
  cadY: TIPPER_SOUTH_Y,
  tiltDeg: 0,
  clampLocked: false,
  pinExtracted: false,
  leftDoorDeg: 0,
  rightDoorDeg: 0,
  vibrating: false,
}

const TIPPER_NORTH_STANDBY: TipperPose = {
  cadX: TIPPER_WAIT_X,
  cadY: TIPPER_NORTH_Y,
  tiltDeg: 0,
  clampLocked: false,
  pinExtracted: false,
  leftDoorDeg: 0,
  rightDoorDeg: 0,
  vibrating: false,
  stageLabel: '北侧平行东西轨待命接箱',
}

const LOADER_HOME: SiloLoaderPose = {
  cadX: SILO09.cadX,
  cadY: SILO09.cadY,
  spoutHeight: 5.5,
  active: false,
  loadedTons: 0,
  targetTons: 32.0,
}

// Transverse North-facing Tank Truck docked under SILO-09 (headingDeg = -90° = facing +Y North; center dome -1.65m sits right at SILO09.cadY!)
const TANKER_STANDBY_STAGING: VehiclePose = { cadX: 4608.0, cadY: 1631.6, headingDeg: 180 }
const FLATBED_STANDBY_STAGING: VehiclePose = { cadX: 3758.2, cadY: SITE_LAYOUT_V4.rebar.truckLoadingY, headingDeg: 0 }
const TANKER_DOCKED: VehiclePose = { cadX: SILO09.cadX, cadY: SILO09.cadY + 1.65, headingDeg: -90 }

const WB_IN_COS = Math.cos(((WB_IN.angleDeg ?? 10.95) * Math.PI) / 180)
const WB_IN_SIN = Math.sin(((WB_IN.angleDeg ?? 10.95) * Math.PI) / 180)
const WB_IN_EAST_PT: [number, number] = [WB_IN.cadX + 14.0 * WB_IN_COS, WB_IN.cadY + 14.0 * WB_IN_SIN]
const WB_IN_WEST_PT: [number, number] = [WB_IN.cadX - 14.0 * WB_IN_COS, WB_IN.cadY - 14.0 * WB_IN_SIN]

const WB_OUT_COS = Math.cos(((WB_OUT.angleDeg ?? 59.0) * Math.PI) / 180)
const WB_OUT_SIN = Math.sin(((WB_OUT.angleDeg ?? 59.0) * Math.PI) / 180)
const WB_OUT_SW_PT: [number, number] = [WB_OUT.cadX - 14.0 * WB_OUT_COS, WB_OUT.cadY - 14.0 * WB_OUT_SIN]
const WB_OUT_NE_PT: [number, number] = [WB_OUT.cadX + 14.0 * WB_OUT_COS, WB_OUT.cadY + 14.0 * WB_OUT_SIN]

// Pre-computed corner-filleted 60fps road polylines (zero per-frame allocations, C1 continuous velocity into SILO-09 pull-up!)
const BLUE_GATE_TO_WBIN_ROUTE = buildPrecomputedRoute(
  filletPolyline(
    [
      [4612.0, 1631.8],
      [4588.0, 1630.5],
      WB_IN_EAST_PT,
      [WB_IN.cadX, WB_IN.cadY],
    ],
    6.0,
    6,
  ),
  WB_IN_HEADING,
)

const BLUE_PULLUP_ARC_POINTS: Array<[number, number]> = (() => {
  const base = filletPolyline(
    [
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
      [SILO09.cadX - 7.2, 1582.5],
    ],
    11.0,
    8,
  )
  // Seamless quadratic Bezier forward pull-up turn swinging tractor cab smoothly North (0° -> -90°) onto SILO-09 centerline!
  const x0 = SILO09.cadX - 7.2
  const y0 = 1582.5
  const xc = SILO09.cadX - 0.25
  const yc = 1582.55
  const x1 = SILO09.cadX
  const y1 = 1586.0
  for (let s = 1; s <= 16; s++) {
    const u = s / 16
    const omt = 1 - u
    base.push([
      omt * omt * x0 + 2 * omt * u * xc + u * u * x1,
      omt * omt * y0 + 2 * omt * u * yc + u * u * y1,
    ])
  }
  base.push([SILO09.cadX, 1587.2])
  return base
})()

const BLUE_LOOP_TO_SILO09_PULLUP_ROUTE = buildPrecomputedRoute(BLUE_PULLUP_ARC_POINTS, -90)

const BLUE_SILO_NORTH_EXIT_ROUTE = buildPrecomputedRoute(
  [
    [SILO09.cadX, TANKER_DOCKED.cadY],
    [SILO09.cadX, 1582.5],
  ],
  -90,
)

const BLUE_SILO_TO_TRUNK_EAST_ROUTE = buildPrecomputedRoute(
  filletPolyline(
    [
      [SILO09.cadX, 1582.5],
      [4033.0, 1582.5],
      [4033.0, 1613.5],
      [4324.11, 1613.5],
    ],
    8.5,
    6,
  ),
  0,
)

const BLUE_SOUTH_DETOUR_TO_WBOUT_ROUTE = buildPrecomputedRoute(
  filletPolyline(
    [
      [4324.11, 1613.5],
      [4324.11, 1496.8],
      [4496.0, 1496.8],
      [4524.24, 1551.8],
      WB_OUT_SW_PT,
      [WB_OUT.cadX, WB_OUT.cadY],
    ],
    10.5,
    6,
  ),
  WB_OUT_HEADING,
)

const BLUE_WBOUT_TO_EAST_GATE_ROUTE = buildPrecomputedRoute(
  filletPolyline(
    [
      [WB_OUT.cadX, WB_OUT.cadY],
      WB_OUT_NE_PT,
      [4566.0, 1623.5],
      [4588.0, 1626.8],
      [4614.0, 1627.4],
    ],
    7.0,
    6,
  ),
  0,
)

export const BULK_PROCESS_STEPS: BulkStep[] = [
  {
    id: 'bulk-1-train-and-crane-drop',
    phaseIndex: 0,
    title: '1. 东风4D双司机室机车牵引 8车16箱专列进站 · 门吊落箱至剪叉轨行翻箱机',
    narration:
      '东风4D双司机室内燃机车牵引 8 节 1:1 真实比例 X70 集装箱专用平车（13.40m 底架 / 14.36m 标准连挂车距 / 一车两箱 0.46m 锁位净距，共 16 只标准 20ft 散货箱）停靠货2股道；CR-BULK-02 采用 6.02m 齐平顶入式 20ft 吊具纯垂向精准抓起东锁位箱（零穿模），平稳落入 TIPPER-02 重载移动翻箱机托架。',
    durationMs: 22000,
    camera: 'tipper',
    craneStatus: 'ok',
    tipperStatus: 'standby',
    elevatorStatus: 'standby',
    loaderStatus: 'standby',
    opProgress: [0, 18],
    opStatus: 'running',
    siloTons: [58400, 58400],
    safetyDistanceM: [31.5, 24.8],
    interlocks: [
      { label: '东风4D双司机室机车 + 8车16箱标准车钩密接对位（Z=0.39m轨面）', passed: true },
      { label: 'CR-BULK-02 一维直线（-Z→+Z→+Y→-Z）落箱至东侧露天接箱位', passed: true },
      { label: '门吊与翻箱机激光防碰撞测距安全（>24m）', passed: true },
    ],
  },
  {
    id: 'bulk-2-tipper-rail-and-clamp',
    phaseIndex: 1,
    title: '2. 重载翻箱机入棚对位 · 四对抱臂锁紧 · 自动拔销器拔栓并推开西端双扇箱门',
    narration:
      '吊具升离后，TIPPER-02 重载移动翻箱机（含南侧双柱液压管束塔、北侧工程蓝液压泵站与 A 字支腿）载箱西行入棚对位 42m³ 料斗东缘；四对红蓝液压抱箱臂合拢锁死箱体 → 西端工程蓝自动拔销机构拔出 4 根竖向门锁插销 → 先预开 12° 排气泄压微缝 → 顶部液压推门机械臂将集装箱西端双扇大门平稳推开至 105° 并防回弹锁定！',
    durationMs: 20000,
    camera: 'tipper',
    craneStatus: 'standby',
    tipperStatus: 'ok',
    elevatorStatus: 'standby',
    loaderStatus: 'standby',
    opProgress: [18, 34],
    opStatus: 'running',
    siloTons: [58400, 58400],
    safetyDistanceM: [24.8, 19.6],
    interlocks: [
      { label: '重载翻箱机停稳 42m³ 料斗东缘（X=3856.47）+ 四对液压抱箱臂锁紧', passed: true },
      { label: '西端工程蓝自动拔销器拔除门锁杆 → 右门 12° 排气 → 双扇大门推开至 105° 锁定', passed: true },
      { label: '西墙高位白色斜口吸尘罩微负压建立 + 脉冲布袋除尘风机就绪', passed: true },
    ],
  },
  {
    id: 'bulk-3-tip-bellows-belt-silo',
    phaseIndex: 2,
    title: '3. 顺轨前倾 75° 卸入中空42m³锥斗 → 18.4m地下通廊 → 后方40m斗提机 → 7°斜槽入 SILO-09',
    narration:
      '严格遵循 CAD《A-A剖面图》全链路级联：① 托架绕西下铰轴顺轨向西前倾 75°（前侧无任何斜挡板），粉煤灰穿过敞口格栅直泻中空 42m³ 锥斗，扬尘由西墙高处白色斜口罩吸入脉冲布袋除尘器并经 13° 绿色螺旋输送机返灰回斗；② 斗底旋转给料阀开启，经 18.4m 地下斜向封闭通廊向北直达后方 40m 斗提机 ELV-02 底坑；③ ELV-02 唤醒提升至 +40.51m，经蓝框南排 7.0° 空气斜槽与第 5 列北支槽汇入粉煤灰一区 SILO-09（实时涨库 +35t）！',
    durationMs: 28000,
    camera: 'tipper',
    craneStatus: 'standby',
    tipperStatus: 'ok',
    elevatorStatus: 'ok',
    loaderStatus: 'standby',
    opProgress: [34, 58],
    opStatus: 'running',
    siloTons: [58400, 58435],
    safetyDistanceM: [26.0, 26.0],
    interlocks: [
      { label: '① 75°前倾重力下料 → 中空 42m³ 锥斗 + 白斜口罩收尘 & 13°螺旋返灰闭环', passed: true },
      { label: '② 斗底旋转给料阀 → 18.4m 地下透视通廊向北唤醒后方 ELV-02 底坑', passed: true },
      { label: '③ ELV-02 (+40.51m) → 7.0° 空气斜槽 → 北支槽联动 SILO-09 涨库 (+35t)', passed: true },
    ],
  },
  {
    id: 'bulk-4-close-return-rail-crane',
    phaseIndex: 3,
    title: '4. 助流清仓 · 75°→0° 平稳回落锁门 · 东退露天位由门吊吊回双箱平车',
    narration:
      '料斗清空停震 → 托架由 75° 顺畅回落至 0° 水平位并闭合锁死西端双门 → TIPPER-02 沿东西轨道东退至露天接箱位（X: 3856.47 → 3869.20）解锁扭锁 → CR-BULK-02 一维直线（-Z→+Z→-Y→-Z）将空箱放回第 6 节平车东锁位。',
    durationMs: 24000,
    camera: 'tipper',
    craneStatus: 'ok',
    tipperStatus: 'ok',
    elevatorStatus: 'standby',
    loaderStatus: 'standby',
    opProgress: [58, 72],
    opStatus: 'running',
    siloTons: [58435, 58435],
    safetyDistanceM: [25.0, 22.0],
    interlocks: [
      { label: '75°→0° 回落水平 + 西端双门闭合插销复核 ✓', passed: true },
      { label: '翻箱机东退至露天接箱位（X=3869.2）解锁四角扭锁', passed: true },
      { label: 'CR-BULK-02 将空箱平稳归位货2平车东锁位（保持一车两箱）', passed: true },
    ],
  },
  {
    id: 'bulk-5-tanker-weigh-in-and-dock',
    phaseIndex: 4,
    title: '5. 蓝色粉煤灰单向流线：靠右过初磅 → 西外环绕行 → 镜头前置特写看罐车丝滑倒车入 SILO-09',
    narration:
      '60帧零抖动跟拍粉煤灰罐车（B项·88219）执行蓝色标准流线：东大门靠右进站过 WB-TRUCK-02 初磅（14.2t）→ 西外环单向绕行转入筒仓北集散道（Y=1582.5）；在罐车驶抵前镜头0.65s一步切入 SILO-09 北口无遮挡特写机位静候，完整呈现罐车丝滑减速进画、向前摆正车头朝北、挂倒挡停顿及从第一帧起缓速向南横向倒车驶入 SILO-09 12柱净空底座的全过程！',
    durationMs: 28000,
    camera: 'weighbridge',
    craneStatus: 'standby',
    tipperStatus: 'standby',
    elevatorStatus: 'standby',
    loaderStatus: 'standby',
    opProgress: [72, 85],
    opStatus: 'running',
    siloTons: [58435, 58435],
    safetyDistanceM: [28.0, 29.5],
    interlocks: [
      { label: '东门靠右进站 → WB-TRUCK-02 初磅 14.2t → 西外环单向绕行零交叉', passed: true },
      { label: '筒仓北道摆正车头朝北 → 横向倒车驶入 SILO-09（12柱双向净空底座）', passed: true },
      { label: 'SILO-09 库底电子围栏闭锁 + 静电接地 < 4Ω ✓', passed: true },
    ],
  },
  {
    id: 'bulk-6-silo-load-and-weigh-out',
    phaseIndex: 5,
    title: '6. SILO-09 仓底定量接灰（32.0t）· 正向北出 → 绕机电库南侧 → 过出口磅靠右离场',
    narration:
      '特写聚焦刚才入料的同一座粉煤灰一区 SILO-09：仓底定量散装机（LOADER-02）下放对接罐口，满装 32.0t 自动停料收管（SILO-09 仓容同步扣减 -32t）；装毕罐车无需掉头直接正向朝北驶回筒仓北道（Y=1582.5），东行至 20 列筒仓东端（X=4033）北折汇入主干道南幅东行，在停车场西侧南折绕行机电仓库南侧道路，经东南斜向出口重车磅 WB-TRUCK-01 复磅 46.2t 后沿东门南侧车道靠右出站！',
    durationMs: 34000,
    camera: 'loader',
    craneStatus: 'standby',
    tipperStatus: 'standby',
    elevatorStatus: 'standby',
    loaderStatus: 'ok',
    opProgress: [85, 100],
    opStatus: 'done',
    siloTons: [58435, 58403],
    safetyDistanceM: [30.0, 32.0],
    interlocks: [
      { label: 'LOADER-02 定量装灰 32.0 t 停料 + 底阀关闭复核 ✓', passed: true },
      { label: '正向北出筒仓北道 → 仓群东端北上主干道 → 南绕机电仓库零逆行', passed: true },
      { label: 'WB-TRUCK-01（+59°斜交磅）复磅 46.2 t → 东大门靠右驶离场站', passed: true },
    ],
    alert: {
      id: 'DEMO-SILO-09-BATCH',
      level: 'critical',
      targetId: 'LOADER-02',
      targetName: '粉煤灰一区 9# 筒仓定量散装机 #09',
      message:
        'SILO-09 批次发运达联锁核验节点（罐车 B项·88219 满载 32.0t 粉煤灰完成 46.2t 出口复磅待签发出厂），请核查厂家 PLC 状态与关联视频后进入 S1 处置。',
      interlockReceipt: {
        sourceSystem: 'S1-PSMS',
        safetyDistanceM: 14.6,
        actions: ['声光报警', '核查厂家PLC与视频', '转S1装卸工艺管理确认'],
      },
    },
  },
]

export class BulkProcessDemoController implements ProcessControllerHandle {
  readonly kind = 'bulk' as const
  private readonly runtime: UnifiedProcessRuntime
  private readonly onChange: (state: ProcessDemoState) => void
  private rafId: number | null = null
  private stepIndex = 0
  private elapsedMs = 0
  private lastTick = 0
  private lastEmitAt = 0
  private running = false
  private completed = false
  private singleStep = false
  private lastReplayGantryId = 'CR-BULK-02'
  private lastReplayTipperId = 'TIPPER-02'
  private lastReplayElevatorId = 'ELV-02'
  private lastReplayLoaderId = 'LOADER-02'
  private readonly siloRouteCache = new Map<
    string,
    {
      pullup: PrecomputedRoute
      northExit: PrecomputedRoute
      toTrunkEast: PrecomputedRoute
      dockedPose: VehiclePose
    }
  >()

  constructor(runtime: UnifiedProcessRuntime, onChange: (state: ProcessDemoState) => void) {
    this.runtime = runtime
    this.onChange = onChange
  }

  setSingleStep(enabled: boolean) {
    this.singleStep = enabled
  }

  private scheduleNextFrame() {
    if (!this.running) return
    this.rafId = requestAnimationFrame(() => this.tick())
  }

  private cancelScheduledFrame() {
    if (this.rafId !== null) {
      cancelAnimationFrame(this.rafId)
      this.rafId = null
    }
  }

  start() {
    if (this.completed) this.reset()
    if (this.running) return
    const currentStep = BULK_PROCESS_STEPS[this.stepIndex]
    if (this.elapsedMs >= currentStep.durationMs) {
      if (this.stepIndex < BULK_PROCESS_STEPS.length - 1) {
        this.stepIndex += 1
        this.elapsedMs = 0
      } else {
        this.elapsedMs = 0
      }
    }
    const resuming = this.elapsedMs > 0
    this.running = true
    this.lastTick = performance.now()
    this.lastEmitAt = 0
    const step = BULK_PROCESS_STEPS[this.stepIndex]
    this.runtime.resetUserCameraHold?.()
    if (!resuming) {
      this.runtime.trackPoint?.(null)
      this.apply(step, 0)
    } else {
      this.apply(step, Math.min(1, this.elapsedMs / step.durationMs))
    }
    this.emitState(Math.min(1, this.elapsedMs / step.durationMs))
    this.scheduleNextFrame()
  }

  pause() {
    this.cancelScheduledFrame()
    this.running = false
    const step = BULK_PROCESS_STEPS[this.stepIndex]
    this.emitState(step ? Math.min(1, this.elapsedMs / step.durationMs) : 0)
  }

  private syncEightCarBulkTrain(wagonShiftX: number) {
    for (let i = 0; i < 8; i++) {
      const wx = ACTIVE_WAGON_X + (i - 5) * WAGON_PITCH + wagonShiftX
      this.runtime.setVehiclePose(`WAGON-BULK-0${i + 1}`, { cadX: wx, cadY: TRACK_H2_Y, headingDeg: 0 }, RAIL_TOP_Z)
    }
    // Companion West container on WAGON-BULK-06 (`1车2箱` 1:1 X70 proportion: 0.462m center twistlock gap)
    this.runtime.setVehiclePose(
      'CONT-BULK-02',
      { cadX: ACTIVE_WAGON_X - 3.26 + wagonShiftX, cadY: TRACK_H2_Y, headingDeg: 0 },
      1.70,
      0,
      0,
    )
    // Coupled DF4D/8B double-cab locomotive at East head of the 8-car consist
    const locoX = ACTIVE_WAGON_X + 2 * WAGON_PITCH + LOCO_COUPLE_GAP + wagonShiftX
    this.runtime.setVehiclePose('LOCO-BULK-01', { cadX: locoX, cadY: TRACK_H2_Y, headingDeg: 0 }, RAIL_TOP_Z)
  }

  private resetSceneBaseline() {
    this.runtime.trackPoint?.(null)
    this.runtime.clearAlerts()
    this.runtime.setDeviceStatus('CR-BULK-02', 'standby')
    this.runtime.setDeviceStatus('TIPPER-02', 'standby')
    this.runtime.setDeviceStatus('TIPPER-06', 'standby')
    this.runtime.setDeviceStatus('ELV-02', 'standby')
    this.runtime.setEquipmentLabel('ELV-02', 'ELV-02 · 待机')
    this.runtime.setDeviceStatus('LOADER-02', 'standby')
    this.runtime.setStockyardQuantity('CARGO-04', 58400)
    this.runtime.setSiloInventory?.('SILO-09', 1820)
    this.runtime.setOperationState('OP-240802', 0, 'queued')
    this.runtime.setCranePose('CR-BULK-02', CR_HOME)
    this.runtime.setTipperPose('TIPPER-02', TIPPER_WAIT)
    this.runtime.setTipperPose('TIPPER-06', TIPPER_NORTH_STANDBY)
    this.runtime.setLoaderPose('LOADER-02', LOADER_HOME)
    this.syncEightCarBulkTrain(0)
    this.runtime.setActorVisible('CARGO-COIL-ACTIVE', false)
    this.runtime.setVehiclePose('CONT-BULK-01', { cadX: TIPPER_WAIT_X, cadY: TRACK_H2_Y, headingDeg: 0 }, 1.70, 0, 0)
    this.runtime.setVehiclePose('TRUCK-TANK-01', TANKER_STANDBY_STAGING, -0.14)
    this.runtime.setVehiclePose('TRUCK-FLAT-01', FLATBED_STANDBY_STAGING, 0.06)
    this.runtime.setProcessHighlight({
      suctionPipeActive: false,
      dustReturnActive: false,
      beltConveyorActive: false,
      elevatorActive: false,
      airSlideActive: false,
      activeSiloId: null,
      spoutActive: false,
      antiCollisionActive: false,
      laserFromPos: null,
      laserTargetPos: null,
      fenceActive: false,
      underSiloFenceActive: false,
      wbInText: '',
      wbOutText: '',
      bayWarningPos: null,
      bayWarningText: '',
      activeVehicleBadge: null,
    })
  }

  reset() {
    this.pause()
    this.stepIndex = 0
    this.elapsedMs = 0
    this.completed = false
    this.resetSceneBaseline()
    this.runtime.requestRender()
    this.emitState(0)
  }

  jumpToStep(stepIndex: number, autoPlay = true) {
    this.cancelScheduledFrame()
    this.running = false
    this.runtime.resetUserCameraHold?.()
    const target = Math.max(0, Math.min(BULK_PROCESS_STEPS.length - 1, Math.floor(stepIndex)))
    this.stepIndex = target
    this.elapsedMs = 0
    this.completed = false
    this.resetSceneBaseline()
    const step = BULK_PROCESS_STEPS[target]
    if (autoPlay) {
      this.apply(step, 0)
      this.running = true
      this.lastTick = performance.now()
      this.lastEmitAt = 0
      this.emitState(0)
      this.scheduleNextFrame()
    } else {
      const previewT =
        step.id === 'bulk-3-tip-bellows-belt-silo'
          ? 0.82
          : step.id === 'bulk-4-close-return-rail-crane'
            ? 0.56
            : step.id === 'bulk-5-tanker-weigh-in-and-dock'
              ? 0.84
              : step.id === 'bulk-6-silo-load-and-weigh-out'
                ? 0.24
                : 0.50
      this.elapsedMs = Math.round(step.durationMs * previewT)
      this.apply(step, previewT)
      this.emitState(previewT)
    }
  }

  /**
   * 供 TaskID 历史回放播放器调用的高性能无副作用渲染方法：
   * 按目标骨架阶段、归一化进度与日志解析出的真实设备上下文（replayActors）直接渲染对应翻箱机/门吊/筒仓/散装机与车辆姿态，
   * 不启动 rAF，不触发默认 demo 告警；replayMode=true 时保留用户总图自由缩放。
   */
  renderAt(
    stepIndex: number,
    fraction: number,
    options?: { replayMode?: boolean; replayActors?: ReplayActorsContext },
  ) {
    this.cancelScheduledFrame()
    this.running = false
    const target = Math.max(0, Math.min(BULK_PROCESS_STEPS.length - 1, Math.floor(stepIndex)))
    const t = clamp01(fraction)
    const replayMode = Boolean(options?.replayMode)
    const stepChanged = this.stepIndex !== target || this.elapsedMs === 0
    this.stepIndex = target
    const step = BULK_PROCESS_STEPS[target]
    this.elapsedMs = Math.round(step.durationMs * t)
    this.completed = target === BULK_PROCESS_STEPS.length - 1 && t >= 1
    if (stepChanged && !replayMode) {
      this.resetSceneBaseline()
    }
    this.apply(step, t, replayMode, options?.replayActors)
    if (!replayMode) {
      this.emitState(t)
    }
    this.runtime.requestRender()
  }

  prevStep(autoPlay = true) {
    this.jumpToStep(Math.max(0, this.stepIndex - 1), autoPlay)
  }

  nextStep(autoPlay = true) {
    this.jumpToStep(Math.min(BULK_PROCESS_STEPS.length - 1, this.stepIndex + 1), autoPlay)
  }

  destroy() {
    this.reset()
  }

  private tick() {
    if (!this.running) return
    const now = performance.now()
    this.elapsedMs += Math.min(now - this.lastTick, 350)
    this.lastTick = now
    const step = BULK_PROCESS_STEPS[this.stepIndex]
    const t = Math.min(this.elapsedMs / step.durationMs, 1)
    this.apply(step, t)

    if (t >= 1) {
      if (step.alert) this.runtime.addAlert(step.alert)
      if (this.stepIndex === BULK_PROCESS_STEPS.length - 1) {
        this.pause()
        this.completed = true
        return
      } else if (this.singleStep) {
        this.pause()
        return
      } else {
        this.stepIndex += 1
        this.elapsedMs = 0
        this.lastEmitAt = 0
        this.runtime.resetUserCameraHold?.()
        this.emitState(0)
      }
    } else if (now - this.lastEmitAt >= 120) {
      this.lastEmitAt = now
      this.emitState(t)
    }
    this.scheduleNextFrame()
  }

  private getOrBuildSiloRoutes(silo: (typeof SITE_LAYOUT_V4.ash.silos)[number]) {
    if (silo.id === SILO09.id) {
      return {
        pullup: BLUE_LOOP_TO_SILO09_PULLUP_ROUTE,
        northExit: BLUE_SILO_NORTH_EXIT_ROUTE,
        toTrunkEast: BLUE_SILO_TO_TRUNK_EAST_ROUTE,
        dockedPose: TANKER_DOCKED,
      }
    }
    const cached = this.siloRouteCache.get(silo.id)
    if (cached) return cached

    const dockedPose: VehiclePose = { cadX: silo.cadX, cadY: silo.cadY + 1.65, headingDeg: -90 }
    const pullupPts: Array<[number, number]> = filletPolyline(
      [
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
        [silo.cadX - 7.2, 1582.5],
      ],
      11.0,
      8,
    )
    const x0 = silo.cadX - 7.2
    const y0 = 1582.5
    const xc = silo.cadX - 0.25
    const yc = 1582.55
    const x1 = silo.cadX
    const y1 = 1586.0
    for (let s = 1; s <= 16; s++) {
      const u = s / 16
      const omt = 1 - u
      pullupPts.push([
        omt * omt * x0 + 2 * omt * u * xc + u * u * x1,
        omt * omt * y0 + 2 * omt * u * yc + u * u * y1,
      ])
    }
    pullupPts.push([silo.cadX, 1587.2])

    const entry = {
      pullup: buildPrecomputedRoute(pullupPts, -90),
      northExit: buildPrecomputedRoute(
        [
          [silo.cadX, dockedPose.cadY],
          [silo.cadX, 1582.5],
        ],
        -90,
      ),
      toTrunkEast: buildPrecomputedRoute(
        filletPolyline(
          [
            [silo.cadX, 1582.5],
            [4033.0, 1582.5],
            [4033.0, 1613.5],
            [4324.11, 1613.5],
          ],
          8.5,
          6,
        ),
        0,
      ),
      dockedPose,
    }
    this.siloRouteCache.set(silo.id, entry)
    return entry
  }

  private resolveBulkActors(replayActors?: ReplayActorsContext) {
    if (!replayActors) {
      return {
        activeGantryId: 'CR-BULK-02' as const,
        activeGantrySpec: BULK_CR02,
        activeComplex: COMPLEX2,
        activeTipperId: 'TIPPER-02',
        partnerTipperId: 'TIPPER-06',
        isNorthRail: false,
        activeElevatorId: 'ELV-02',
        activeSilo: SILO09,
        activeLoaderId: 'LOADER-02',
      }
    }
    const tipperNumRaw = Number.parseInt((replayActors.tipperId || 'TIPPER-02').replace(/\D+/g, ''), 10)
    const tipperNum = Number.isFinite(tipperNumRaw) && tipperNumRaw >= 1 && tipperNumRaw <= 8 ? tipperNumRaw : 2
    const isNorthRail = tipperNum >= 5
    const complexIdx = (tipperNum - 1) % 4
    const activeComplex = SITE_LAYOUT_V4.ash.unloadingComplexes[complexIdx] ?? COMPLEX2
    const activeTipperId = `TIPPER-0${tipperNum}`
    const partnerTipperId = isNorthRail ? `TIPPER-0${tipperNum - 4}` : `TIPPER-0${tipperNum + 4}`
    const activeGantryId: 'CR-BULK-01' | 'CR-BULK-02' | 'CR-BULK-03' =
      replayActors.bulkGantryId === 'CR-BULK-01' || replayActors.bulkGantryId === 'CR-BULK-03'
        ? replayActors.bulkGantryId
        : 'CR-BULK-02'
    const activeGantrySpec =
      SITE_LAYOUT_V4.ash.bulkGantries.find((g) => g.id === activeGantryId) ?? BULK_CR02
    const activeSilo =
      SITE_LAYOUT_V4.ash.silos.find((s) => s.id === replayActors.siloId) ?? SILO09
    const activeElevatorId = replayActors.elevatorId || activeComplex.elevatorId || 'ELV-02'
    const activeLoaderId = replayActors.loaderId || `LOADER-0${activeSilo.moduleIndex || 2}`
    return {
      activeGantryId,
      activeGantrySpec,
      activeComplex,
      activeTipperId,
      partnerTipperId,
      isNorthRail,
      activeElevatorId,
      activeSilo,
      activeLoaderId,
    }
  }

  /**
   * 驱动散料门吊前先按西→东同轨顺序让位相邻散料门吊（保持 ≥30m 安全中心距，满足 sceneGeometryGuard 防撞红线）。
   */
  private positionBulkGantriesSafely(activeGantryId: 'CR-BULK-01' | 'CR-BULK-02' | 'CR-BULK-03', activePose: CranePose) {
    const gantries = SITE_LAYOUT_V4.ash.bulkGantries
    const runway = SITE_LAYOUT_V4.ash.craneRunway
    const safeMin = runway.minX + 10.0
    const safeMax = runway.maxX - 10.0
    const clearGap = 30.0
    const g1 = gantries[0]
    const g2 = gantries[1]
    const g3 = gantries[2]

    if (activeGantryId === 'CR-BULK-01') {
      const targetX = Math.max(safeMin, Math.min(safeMax - clearGap * 2, activePose.gantryX))
      const g2X = Math.min(safeMax - clearGap, Math.max(g2.cadX, targetX + clearGap))
      const g3X = Math.min(safeMax, Math.max(g3.cadX, g2X + clearGap))
      this.runtime.setCranePose('CR-BULK-03', { ...CR_HOME, gantryX: g3X, gantryY: g3.cadY })
      this.runtime.setCranePose('CR-BULK-02', { ...CR_HOME, gantryX: g2X, gantryY: g2.cadY })
      this.runtime.setCranePose('CR-BULK-01', { ...activePose, gantryX: targetX, gantryY: g1.cadY })
      return
    }
    if (activeGantryId === 'CR-BULK-03') {
      const targetX = Math.max(safeMin + clearGap * 2, Math.min(safeMax, activePose.gantryX))
      const g2X = Math.max(safeMin + clearGap, Math.min(g2.cadX, targetX - clearGap))
      const g1X = Math.max(safeMin, Math.min(g1.cadX, g2X - clearGap))
      this.runtime.setCranePose('CR-BULK-01', { ...CR_HOME, gantryX: g1X, gantryY: g1.cadY })
      this.runtime.setCranePose('CR-BULK-02', { ...CR_HOME, gantryX: g2X, gantryY: g2.cadY })
      this.runtime.setCranePose('CR-BULK-03', { ...activePose, gantryX: targetX, gantryY: g3.cadY })
      return
    }
    const targetX = Math.max(safeMin + clearGap, Math.min(safeMax - clearGap, activePose.gantryX))
    const g1X = Math.max(safeMin, Math.min(g1.cadX, targetX - clearGap))
    const g3X = Math.min(safeMax, Math.max(g3.cadX, targetX + clearGap))
    this.runtime.setCranePose('CR-BULK-01', { ...CR_HOME, gantryX: g1X, gantryY: g1.cadY })
    this.runtime.setCranePose('CR-BULK-03', { ...CR_HOME, gantryX: g3X, gantryY: g3.cadY })
    this.runtime.setCranePose('CR-BULK-02', { ...activePose, gantryX: targetX, gantryY: g2.cadY })
  }

  private apply(step: BulkStep, t: number, replayMode = false, replayActors?: ReplayActorsContext) {
    const {
      activeGantryId,
      activeGantrySpec,
      activeComplex,
      activeTipperId,
      partnerTipperId,
      isNorthRail,
      activeElevatorId,
      activeSilo,
      activeLoaderId,
    } = this.resolveBulkActors(replayActors)

    const waitX = activeComplex.tipperWaitX ?? activeComplex.tipperParkX
    const unloadX = activeComplex.tipperUnloadX
    const southY = activeComplex.tipperSouthY ?? activeComplex.tipperRailY
    const northY = activeComplex.tipperNorthY ?? activeComplex.tipperNorthRailY ?? 1529.55
    const activeRailY = isNorthRail ? northY : southY
    const partnerRailY = isNorthRail ? southY : northY
    const hopperX = activeComplex.hopperCenterX ?? activeComplex.cadX
    const normalTilt = activeComplex.normalTiltDeg ?? NORMAL_TILT_DEG
    const crTrackOff = TRACK_H2_Y - activeGantrySpec.cadY
    const crWaitOff = activeRailY - activeGantrySpec.cadY
    const activeCrHome: CranePose = {
      gantryX: waitX,
      gantryY: activeGantrySpec.cadY,
      trolleyOffset: crTrackOff,
      hoistHeight: 14.5,
      payloadTons: 0,
    }
    const activeTipperWait: TipperPose = {
      cadX: waitX,
      cadY: activeRailY,
      tiltDeg: 0,
      clampLocked: false,
      pinExtracted: false,
      leftDoorDeg: 0,
      rightDoorDeg: 0,
      vibrating: false,
    }
    const partnerTipperStandby: TipperPose = {
      cadX: waitX,
      cadY: partnerRailY,
      tiltDeg: 0,
      clampLocked: false,
      pinExtracted: false,
      leftDoorDeg: 0,
      rightDoorDeg: 0,
      vibrating: false,
      stageLabel: isNorthRail ? '南侧平行东西轨待命接箱' : '北侧平行东西轨待命接箱',
    }
    const siloRoutes = this.getOrBuildSiloRoutes(activeSilo)
    const activeTankerDocked = siloRoutes.dockedPose

    // 切换不同任务的回放设备时，将上一任务的旧设备复位回待命位
    if (this.lastReplayTipperId && this.lastReplayTipperId !== activeTipperId) {
      const prevNum = Number.parseInt(this.lastReplayTipperId.replace(/\D+/g, ''), 10)
      if (Number.isFinite(prevNum) && prevNum >= 1 && prevNum <= 8) {
        const prevCpx = SITE_LAYOUT_V4.ash.unloadingComplexes[(prevNum - 1) % 4] ?? COMPLEX2
        this.runtime.setDeviceStatus(this.lastReplayTipperId, 'standby')
        this.runtime.setTipperPose(this.lastReplayTipperId, {
          cadX: prevCpx.tipperWaitX ?? prevCpx.tipperParkX,
          cadY: prevNum >= 5 ? (prevCpx.tipperNorthY ?? 1529.55) : (prevCpx.tipperSouthY ?? 1523.85),
          tiltDeg: 0,
          clampLocked: false,
          pinExtracted: false,
          leftDoorDeg: 0,
          rightDoorDeg: 0,
          vibrating: false,
        })
      }
    }
    if (this.lastReplayGantryId && this.lastReplayGantryId !== activeGantryId) {
      this.runtime.setDeviceStatus(this.lastReplayGantryId, 'standby')
    }
    if (this.lastReplayElevatorId && this.lastReplayElevatorId !== activeElevatorId) {
      this.runtime.setDeviceStatus(this.lastReplayElevatorId, 'standby')
    }
    if (this.lastReplayLoaderId && this.lastReplayLoaderId !== activeLoaderId) {
      this.runtime.setDeviceStatus(this.lastReplayLoaderId, 'standby')
    }
    this.lastReplayGantryId = activeGantryId
    this.lastReplayTipperId = activeTipperId
    this.lastReplayElevatorId = activeElevatorId
    this.lastReplayLoaderId = activeLoaderId

    for (const gid of ['CR-BULK-01', 'CR-BULK-02', 'CR-BULK-03'] as const) {
      this.runtime.setDeviceStatus(gid, gid === activeGantryId ? step.craneStatus : 'standby')
    }
    this.runtime.setDeviceStatus(activeTipperId, step.tipperStatus)
    this.runtime.setDeviceStatus(partnerTipperId, 'standby')
    if (step.id === 'bulk-3-tip-bellows-belt-silo') {
      const elvAwake = t >= 0.50
      this.runtime.setDeviceStatus(activeElevatorId, elvAwake ? 'ok' : 'standby')
      this.runtime.setEquipmentLabel(
        activeElevatorId,
        !elvAwake
          ? `${activeElevatorId} · 待接地下通廊来灰`
          : t < 0.66
            ? `${activeElevatorId} · 垂直提灰中 (180t/h)`
            : `${activeElevatorId} · 卸入7.0°空气斜槽 (+40.51m)`,
      )
    } else {
      this.runtime.setDeviceStatus(activeElevatorId, step.elevatorStatus)
      this.runtime.setEquipmentLabel(
        activeElevatorId,
        step.elevatorStatus === 'ok' ? `${activeElevatorId} · 运行` : `${activeElevatorId} · 待机`,
      )
    }
    this.runtime.setDeviceStatus(activeLoaderId, step.loaderStatus)

    let siloRatio = t
    let siloTonsVal = 1820
    if (step.id === 'bulk-1-train-and-crane-drop' || step.id === 'bulk-2-tipper-rail-and-clamp') {
      siloTonsVal = 1820
    } else if (step.id === 'bulk-3-tip-bellows-belt-silo') {
      siloRatio = clamp01((t - 0.66) / 0.34)
      siloTonsVal = Math.round(lerp(1820, 1855, siloRatio))
    } else if (step.id === 'bulk-4-close-return-rail-crane' || step.id === 'bulk-5-tanker-weigh-in-and-dock') {
      siloTonsVal = 1855
    } else if (step.id === 'bulk-6-silo-load-and-weigh-out') {
      siloRatio = clamp01((t - 0.10) / 0.24)
      siloTonsVal = Math.round(lerp(1855, 1823, siloRatio))
    }
    this.runtime.setStockyardQuantity('CARGO-04', Math.round(lerp(step.siloTons[0], step.siloTons[1], siloRatio)))
    this.runtime.setSiloInventory?.(activeSilo.id, siloTonsVal)
    this.runtime.setOperationState(
      'OP-240802',
      Math.round(lerp(step.opProgress[0], step.opProgress[1], t)),
      t >= 1 ? step.opStatus : 'running',
    )

    let crPose: CranePose = activeCrHome
    let tpPose: TipperPose = { ...activeTipperWait, stageLabel: '东侧东西轨待命接箱' }
    let wagonShiftX = 0
    let containerMode: 'wagon' | 'crane' | 'tipper' = 'wagon'
    let tankerPose: VehiclePose = TANKER_STANDBY_STAGING
    let spoutNorm = 0
    let spoutPouring = false
    let loadedTons = 0

    this.runtime.setTipperPose(partnerTipperId, partnerTipperStandby)

    if (step.id === 'bulk-1-train-and-crane-drop') {
      if (t < 0.34) {
        const p = easeOutCubic(t / 0.34)
        wagonShiftX = lerp(-68, 0, p)
        crPose = {
          gantryX: waitX,
          gantryY: activeGantrySpec.cadY,
          trolleyOffset: crTrackOff,
          hoistHeight: 14.5,
          payloadTons: 0,
        }
        containerMode = 'wagon'
        tpPose = { ...activeTipperWait, stageLabel: `${activeTipperId} 东西轨东端等待接箱` }
      } else if (t < 0.46) {
        const p = easeInOut((t - 0.34) / 0.12)
        crPose = {
          gantryX: waitX,
          gantryY: activeGantrySpec.cadY,
          trolleyOffset: crTrackOff,
          hoistHeight: lerp(14.5, 4.30, p),
          payloadTons: 0,
        }
        containerMode = 'wagon'
        tpPose = { ...activeTipperWait, stageLabel: `${activeGantryId} 纯Z轴垂直下钩对准东锁位箱` }
      } else if (t < 0.60) {
        const p = easeInOut((t - 0.46) / 0.14)
        crPose = {
          gantryX: waitX,
          gantryY: activeGantrySpec.cadY,
          trolleyOffset: crTrackOff,
          hoistHeight: lerp(4.30, 8.8, p),
          payloadTons: 35.0,
        }
        containerMode = 'crane'
        tpPose = { ...activeTipperWait, stageLabel: `${activeGantryId} 纯Z向垂直提箱（35t 散料箱）` }
      } else if (t < 0.76) {
        const p = easeInOut((t - 0.60) / 0.16)
        crPose = {
          gantryX: waitX,
          gantryY: activeGantrySpec.cadY,
          trolleyOffset: lerp(crTrackOff, crWaitOff, p),
          hoistHeight: 8.8,
          payloadTons: 35.0,
        }
        containerMode = 'crane'
        tpPose = { ...activeTipperWait, stageLabel: `${activeGantryId} 纯Y向横移至 ${activeTipperId} 正上方` }
      } else if (t < 0.90) {
        const p = easeInOut((t - 0.76) / 0.14)
        crPose = {
          gantryX: waitX,
          gantryY: activeGantrySpec.cadY,
          trolleyOffset: crWaitOff,
          hoistHeight: lerp(8.8, 4.4, p),
          payloadTons: 35.0,
        }
        containerMode = 'crane'
        tpPose = { ...activeTipperWait, clampLocked: false, stageLabel: '纯Z向缓速垂直落箱入翻箱平台' }
      } else {
        const p = easeInOut((t - 0.90) / 0.10)
        crPose = {
          gantryX: waitX,
          gantryY: activeGantrySpec.cadY,
          trolleyOffset: crWaitOff,
          hoistHeight: lerp(4.4, 14.5, p),
          payloadTons: 0,
        }
        containerMode = 'tipper'
        tpPose = { ...activeTipperWait, clampLocked: false, stageLabel: '落箱就位 · 吊具升离避让' }
      }

      if (!replayMode) {
        this.runtime.trackPoint?.(null)
        this.runtime.focusPoint?.({
          tag: t < 0.34 ? 'bulk-1a-df4d-train-arrive' : 'bulk-1b-crane-drop-mod2',
          cadX: t < 0.34 ? waitX + 6 : waitX - 2.0,
          cadY: t < 0.34 ? 1519.0 : activeRailY,
          cadZ: 5.2,
          radius: 24,
          headingDeg: t < 0.34 ? -28 : 20,
          pitchDeg: t < 0.34 ? -28 : -31,
          range: t < 0.34 ? 92 : 56,
          durationSec: 0.95,
        })
      }

      this.runtime.setProcessHighlight({
        suctionPipeActive: false,
        dustReturnActive: false,
        beltConveyorActive: false,
        elevatorActive: false,
        airSlideActive: false,
        activeSiloId: null,
        spoutActive: false,
        antiCollisionActive: t >= 0.46 && t <= 0.90,
        gapLabelPos: { cadX: waitX, cadY: partnerRailY },
        gapDistanceM: lerp(step.safetyDistanceM[0], step.safetyDistanceM[1], t),
        laserFromPos: { cadX: crPose.gantryX, cadY: crPose.gantryY + crPose.trolleyOffset, cadZ: crPose.hoistHeight },
        laserTargetPos: { cadX: waitX, cadY: partnerRailY, cadZ: 3.2 },
        fenceActive: false,
        underSiloFenceActive: false,
        wbInText: '',
        wbOutText: '',
        bayWarningPos: null,
        bayWarningText: '',
        activeVehicleBadge: null,
      })
    } else if (step.id === 'bulk-2-tipper-rail-and-clamp') {
      const craneRetreat = easeInOut(t / 0.16)
      crPose = {
        gantryX: waitX,
        gantryY: activeGantrySpec.cadY,
        trolleyOffset: lerp(crWaitOff, crTrackOff, craneRetreat),
        hoistHeight: 14.5,
        payloadTons: 0,
      }
      const railTravel = easeInOut((t - 0.08) / 0.38)
      const curX = lerp(waitX, unloadX, railTravel)
      let leftDoorDeg = 0
      let rightDoorDeg = 0
      if (t >= 0.62 && t < 0.74) {
        rightDoorDeg = lerp(0, 12, easeInOut((t - 0.62) / 0.12))
      } else if (t >= 0.74) {
        const openP = easeInOut((t - 0.74) / 0.24)
        leftDoorDeg = lerp(0, 105, openP)
        rightDoorDeg = lerp(12, 105, openP)
      }
      tpPose = {
        cadX: curX,
        cadY: activeRailY,
        tiltDeg: 0,
        clampLocked: t >= 0.46 && t < 0.72,
        pinExtracted: t >= 0.62,
        leftDoorDeg,
        rightDoorDeg,
        vibrating: false,
        stageLabel:
          t < 0.08
            ? '门吊退让 · 重载翻箱机准备西行入棚'
            : t < 0.46
              ? `重载翻箱机西行入卸料棚（X=${curX.toFixed(1)}m）`
              : t < 0.62
                ? '对位42m³料斗东缘 · 四对红蓝液压抱箱臂合拢锁死 ✓'
                : t < 0.74
                  ? `工程蓝拔销器拔除4根门锁杆 · 右门预开 ${Math.round(rightDoorDeg)}° 排气泄压`
                  : `液压开门机械臂推开西端双扇大门 (${Math.round(leftDoorDeg)}°/105°) 锁定 ✓`,
      }
      containerMode = 'tipper'

      if (!replayMode) {
        this.runtime.trackPoint?.(null)
        this.runtime.focusPoint?.({
          tag: 'bulk-mod2-door-open-closeup',
          cadX: HOPPER_X + 1.6,
          cadY: 1525.6,
          cadZ: 4.8,
          radius: 16,
          headingDeg: 26,
          pitchDeg: -29,
          range: 36,
          durationSec: 0.9,
        })
      }

      this.runtime.setProcessHighlight({
        suctionPipeActive: false,
        dustReturnActive: false,
        beltConveyorActive: false,
        elevatorActive: false,
        airSlideActive: false,
        activeSiloId: null,
        spoutActive: false,
        antiCollisionActive: false,
        laserFromPos: null,
        laserTargetPos: null,
        fenceActive: false,
        underSiloFenceActive: false,
        wbInText: '',
        wbOutText: '',
        bayWarningPos: null,
        bayWarningText: '',
        activeVehicleBadge: null,
      })
    } else if (step.id === 'bulk-3-tip-bellows-belt-silo') {
      // Strictly matching CAD A-A剖面图: forward-West downward tilt around (cadX - 3.029, cadY, 1.76) to 75° normal!
      crPose = activeCrHome
      let tiltDeg = 0
      let doorDeg = 18
      let vibrating = false
      let stageLabel = ''

      if (t < 0.14) {
        const p = easeInOut(t / 0.14)
        doorDeg = 105
        tiltDeg = lerp(0, 16, p)
        stageLabel = `双扇大门 105° 敞开锁定 · 双主液压缸顶升启动前倾 ${Math.round(tiltDeg)}°`
      } else if (t < 0.38) {
        const p = easeInOut((t - 0.14) / 0.24)
        doorDeg = 105
        tiltDeg = lerp(16, normalTilt, p)
        stageLabel = `顺轨前倾 ${Math.round(tiltDeg)}°/${normalTilt}° · 重力卸入中空42m³棱锥斗 + 白斜口罩收尘`
      } else if (t < 0.54) {
        doorDeg = 105
        tiltDeg = normalTilt
        vibrating = true
        stageLabel = `保持 ${normalTilt}° 卸灰 · 13°螺旋返灰 + 18.4m地下通廊向北输灰`
      } else if (t < 0.68) {
        doorDeg = 105
        tiltDeg = normalTilt
        vibrating = true
        stageLabel = `地下通廊唤醒后方 ${activeElevatorId} · 40m斗提机垂直提升至 +40.51m`
      } else {
        doorDeg = 105
        tiltDeg = normalTilt
        vibrating = true
        stageLabel = `${activeElevatorId} → 7.0° 空气斜槽 → ${activeSilo.id} 涨库 (${siloTonsVal}t)`
      }

      tpPose = {
        cadX: unloadX,
        cadY: activeRailY,
        tiltDeg,
        clampLocked: false,
        pinExtracted: true,
        leftDoorDeg: doorDeg,
        rightDoorDeg: doorDeg,
        vibrating,
        stageLabel,
      }
      containerMode = 'tipper'

      // Smooth continuous elevated workstation relay camera (ZERO foreground train container occlusion):
      let camX = hopperX + 1.4
      let camY = 1526.2
      let camZ = 5.2
      let camHeading = 14
      let camPitch = -31
      let camRange = 42
      if (t >= 0.42 && t < 0.68) {
        const p1 = easeInOut((t - 0.42) / 0.26)
        camX = lerp(hopperX + 1.4, activeComplex.elevatorCadX - 7.0, p1)
        camY = lerp(1526.2, 1543.5, p1)
        camZ = lerp(5.2, 18.5, p1)
        camHeading = lerp(14, 18, p1)
        camPitch = lerp(-31, -28, p1)
        camRange = lerp(42, 76, p1)
      } else if (t >= 0.68) {
        const p2 = easeInOut((t - 0.68) / 0.32)
        camX = lerp(activeComplex.elevatorCadX - 7.0, activeSilo.cadX + 13.0, p2)
        camY = lerp(1543.5, 1555.0, p2)
        camZ = lerp(18.5, 22.5, p2)
        camHeading = lerp(18, 22, p2)
        camPitch = lerp(-28, -28, p2)
        camRange = lerp(76, 86, p2)
      }
      if (!replayMode) {
        this.runtime.trackPoint?.({
          tag: 'bulk-3-workstation-relay',
          cadX: camX,
          cadY: camY,
          cadZ: camZ,
          headingDeg: camHeading,
          pitchDeg: camPitch,
          range: camRange,
          smoothing: 0.16,
        })
      }

      this.runtime.setProcessHighlight({
        suctionPipeActive: t >= 0.18,
        dustReturnActive: t >= 0.22,
        beltConveyorActive: t >= 0.38,
        elevatorActive: t >= 0.50,
        airSlideActive: t >= 0.66,
        activeSiloId: t >= 0.66 ? activeSilo.id : null,
        spoutActive: false,
        antiCollisionActive: false,
        laserFromPos: null,
        laserTargetPos: null,
        fenceActive: false,
        underSiloFenceActive: false,
        wbInText: '',
        wbOutText: '',
        bayWarningPos: null,
        bayWarningText: '',
        activeVehicleBadge: null,
      })
    } else if (step.id === 'bulk-4-close-return-rail-crane') {
      const tiltBack = t < 0.28 ? lerp(normalTilt, 0, easeInOut(t / 0.28)) : 0
      const doorAngle = t < 0.24 ? 105 : t < 0.38 ? lerp(105, 0, easeInOut((t - 0.24) / 0.14)) : 0
      const railBackX =
        t < 0.38
          ? unloadX
          : t < 0.62
            ? lerp(unloadX, waitX, easeInOut((t - 0.38) / 0.24))
            : waitX

      let stageLabel = ''
      if (t < 0.28) stageLabel = `卸料清仓完成 · ${Math.round(tiltBack)}°→0° 平稳回落水平位`
      else if (t < 0.38) stageLabel = `西侧双扇门闭合锁死（${Math.round(doorAngle)}°→0°）`
      else if (t < 0.62) stageLabel = `沿东西轨道东退回露天接箱位（X=${railBackX.toFixed(1)}m）`
      else if (t < 0.79) stageLabel = `四角扭锁解锁 · ${activeGantryId} 纯Z向下钩抓持空箱`
      else if (t < 0.93) stageLabel = `${activeGantryId} 一维直行（+Z起升→-Y横移）吊回货2股道`
      else stageLabel = '空箱归位平车东锁位 · 单箱闭环完成'

      tpPose = {
        cadX: railBackX,
        cadY: activeRailY,
        tiltDeg: tiltBack,
        clampLocked: t >= 0.36 && t < 0.62,
        pinExtracted: t < 0.36,
        leftDoorDeg: doorAngle,
        rightDoorDeg: doorAngle,
        vibrating: false,
        stageLabel,
      }

      if (t < 0.62) {
        crPose = activeCrHome
        containerMode = 'tipper'
      } else if (t < 0.71) {
        const p = easeInOut((t - 0.62) / 0.09)
        crPose = {
          gantryX: waitX,
          gantryY: activeGantrySpec.cadY,
          trolleyOffset: lerp(crTrackOff, crWaitOff, p),
          hoistHeight: 14.5,
          payloadTons: 0,
        }
        containerMode = 'tipper'
      } else if (t < 0.79) {
        const p = easeInOut((t - 0.71) / 0.08)
        crPose = {
          gantryX: waitX,
          gantryY: activeGantrySpec.cadY,
          trolleyOffset: crWaitOff,
          hoistHeight: lerp(14.5, 4.4, p),
          payloadTons: 0,
        }
        containerMode = 'tipper'
      } else if (t < 0.86) {
        const p = easeInOut((t - 0.79) / 0.07)
        crPose = {
          gantryX: waitX,
          gantryY: activeGantrySpec.cadY,
          trolleyOffset: crWaitOff,
          hoistHeight: lerp(4.4, 8.8, p),
          payloadTons: 3.8,
        }
        containerMode = 'crane'
      } else if (t < 0.93) {
        const p = easeInOut((t - 0.86) / 0.07)
        crPose = {
          gantryX: waitX,
          gantryY: activeGantrySpec.cadY,
          trolleyOffset: lerp(crWaitOff, crTrackOff, p),
          hoistHeight: 8.8,
          payloadTons: 3.8,
        }
        containerMode = 'crane'
      } else {
        const p = easeInOut((t - 0.93) / 0.07)
        crPose = {
          gantryX: waitX,
          gantryY: activeGantrySpec.cadY,
          trolleyOffset: crTrackOff,
          hoistHeight: lerp(8.8, 4.30, p),
          payloadTons: 3.8,
        }
        containerMode = p >= 0.96 ? 'wagon' : 'crane'
      }

      if (!replayMode) {
        this.runtime.trackPoint?.(null)
        this.runtime.focusPoint?.({
          tag: t < 0.62 ? 'bulk-mod2-aa-section-view' : 'bulk-4b-crane-return-mod2',
          cadX: t < 0.62 ? hopperX + 2.2 : waitX - 2.0,
          cadY: t < 0.62 ? 1526.0 : activeRailY,
          cadZ: 5.2,
          radius: 18,
          headingDeg: 18,
          pitchDeg: -31,
          range: t < 0.62 ? 42 : 56,
          durationSec: 0.85,
        })
      }

      this.runtime.setProcessHighlight({
        suctionPipeActive: false,
        dustReturnActive: false,
        beltConveyorActive: false,
        elevatorActive: false,
        airSlideActive: false,
        activeSiloId: null,
        spoutActive: false,
        antiCollisionActive: false,
        laserFromPos: null,
        laserTargetPos: null,
        fenceActive: false,
        underSiloFenceActive: false,
        wbInText: '',
        wbOutText: '',
        bayWarningPos: null,
        bayWarningText: '',
        activeVehicleBadge: null,
      })
    } else if (step.id === 'bulk-5-tanker-weigh-in-and-dock') {
      crPose = activeCrHome
      tpPose = { ...activeTipperWait, stageLabel: '东侧东西轨待命' }
      containerMode = 'wagon'

      const totalLoopLen = siloRoutes.pullup.totalLength
      const closeUpApproachLen = 44.0
      const cruiseLen = Math.max(100, totalLoopLen - closeUpApproachLen)

      if (t < 0.08) {
        tankerPose = samplePrecomputedRouteAtDist(
          BLUE_GATE_TO_WBIN_ROUTE,
          easeInOut(t / 0.08) * BLUE_GATE_TO_WBIN_ROUTE.totalLength,
        )
      } else if (t < 0.14) {
        tankerPose = { cadX: WB_IN.cadX, cadY: WB_IN.cadY, headingDeg: WB_IN_HEADING }
      } else if (t < 0.65) {
        const tau = clamp01((t - 0.14) / 0.51)
        const tauSplit = 0.60
        let distM = 0
        if (tau <= tauSplit) {
          const u1 = tau / tauSplit
          const m1 = ((2 * closeUpApproachLen) / (1 - tauSplit)) * tauSplit
          distM = u1 * u1 * ((3 - 2 * u1) * cruiseLen + (u1 - 1) * m1)
        } else {
          const u2 = (tau - tauSplit) / (1 - tauSplit)
          distM = cruiseLen + closeUpApproachLen * (1 - (1 - u2) * (1 - u2))
        }
        tankerPose = samplePrecomputedRouteAtDist(siloRoutes.pullup, distM)
      } else if (t < 0.70) {
        tankerPose = { cadX: activeSilo.cadX, cadY: 1587.2, headingDeg: -90 }
      } else if (t < 0.94) {
        const revP = easeInOut((t - 0.70) / 0.24)
        tankerPose = {
          cadX: activeSilo.cadX,
          cadY: lerp(1587.2, activeTankerDocked.cadY, revP),
          headingDeg: -90,
        }
      } else {
        tankerPose = activeTankerDocked
      }

      const tankerElev = computeTankerElevation(tankerPose.cadX, tankerPose.cadY)
      if (!replayMode) {
        if (t < 0.41) {
          this.runtime.trackPoint?.({
            tag: 'bulk-5a-blue-loop-follow',
            cadX: tankerPose.cadX,
            cadY: tankerPose.cadY,
            cadZ: tankerElev + 2.6,
            headingDeg: -22,
            pitchDeg: -44,
            range: t < 0.14 ? 195 : 225,
            smoothing: 0.36,
          })
        } else {
          this.runtime.trackPoint?.(null)
          this.runtime.focusPoint?.({
            tag: 'bulk-5b-silo09-reverse-bay',
            cadX: activeSilo.cadX - 1.0,
            cadY: activeSilo.cadY + 5.0,
            cadZ: 3.3,
            radius: 16,
            headingDeg: 156,
            pitchDeg: -17,
            range: 44,
            durationSec: 0.65,
          })
        }
      }

      const badgeText =
        t < 0.08
          ? '粉煤灰罐车 B项·88219 · 靠右驶入初磅'
          : t < 0.14
            ? '粉煤灰罐车 B项·88219 · WB-TRUCK-02 初磅停稳 (14.2t)'
            : t < 0.45
              ? '粉煤灰罐车 B项·88219 · 西外环单向绕行→筒仓北集散道'
              : t < 0.65
                ? `粉煤灰罐车 B项·88219 · 驶抵 ${activeSilo.id} 北口并摆正车头朝北`
                : t < 0.70
                  ? `粉煤灰罐车 B项·88219 · 挂入倒挡对准 ${activeSilo.id} 12柱仓口`
                  : t < 0.94
                    ? `粉煤灰罐车 B项·88219 · 缓速向南横向倒车驶入 ${activeSilo.id} 仓底…`
                    : '粉煤灰罐车 B项·88219 · 倒车入位停稳 · 准备定量接灰 ✓'

      this.runtime.setProcessHighlight({
        suctionPipeActive: false,
        dustReturnActive: false,
        beltConveyorActive: false,
        elevatorActive: false,
        airSlideActive: false,
        activeSiloId: t >= 0.41 ? activeSilo.id : null,
        spoutActive: false,
        antiCollisionActive: false,
        laserFromPos: null,
        laserTargetPos: null,
        fenceActive: false,
        underSiloFenceActive: t >= 0.65,
        underSiloFencePos: { cadX: activeSilo.cadX, cadY: activeSilo.cadY },
        underSiloFenceText:
          t < 0.70
            ? `${activeSilo.id} 仓口对位完成 · 倒车声光引导已开启`
            : t >= 0.94
              ? `${activeSilo.id} 库底电子围栏闭锁 · 静电接地 < 4Ω ✓`
              : `罐车正横向缓速倒车进入 ${activeSilo.id} 12柱净空底座…`,
        wbInText:
          t <= 0.18
            ? t < 0.08
              ? 'WB-TRUCK-02 罐车靠右缓速上磅中…'
              : t < 0.12
                ? 'WB-TRUCK-02 停稳初磅计量中（皮重采集）…'
                : 'WB-TRUCK-02 初磅完成 · 空车皮重 14.2 t ✓'
            : '',
        wbOutText: '',
        bayWarningPos: null,
        bayWarningText: '',
        activeVehicleBadge: { cadX: tankerPose.cadX, cadY: tankerPose.cadY, cadZ: tankerElev, text: badgeText },
      })
    } else if (step.id === 'bulk-6-silo-load-and-weigh-out') {
      crPose = activeCrHome
      tpPose = { ...activeTipperWait, stageLabel: '东侧东西轨待命' }
      containerMode = 'wagon'

      if (t < 0.10) {
        spoutNorm = easeInOut(t / 0.10)
        spoutPouring = false
        loadedTons = 0
        tankerPose = activeTankerDocked
      } else if (t < 0.34) {
        spoutNorm = 1
        spoutPouring = true
        loadedTons = easeInOut((t - 0.10) / 0.24) * 32.0
        tankerPose = activeTankerDocked
      } else if (t < 0.42) {
        spoutNorm = 1 - easeInOut((t - 0.34) / 0.08)
        spoutPouring = false
        loadedTons = 32.0
        tankerPose = activeTankerDocked
      } else if (t < 0.52) {
        loadedTons = 32.0
        tankerPose = samplePrecomputedRouteAtDist(
          siloRoutes.northExit,
          easeInOut((t - 0.42) / 0.10) * siloRoutes.northExit.totalLength,
          -90,
        )
      } else if (t < 0.68) {
        loadedTons = 32.0
        tankerPose = samplePrecomputedRouteAtDist(
          siloRoutes.toTrunkEast,
          easeInOut((t - 0.52) / 0.16) * siloRoutes.toTrunkEast.totalLength,
        )
      } else if (t < 0.86) {
        loadedTons = 32.0
        tankerPose = samplePrecomputedRouteAtDist(
          BLUE_SOUTH_DETOUR_TO_WBOUT_ROUTE,
          easeInOut((t - 0.68) / 0.18) * BLUE_SOUTH_DETOUR_TO_WBOUT_ROUTE.totalLength,
        )
      } else if (t < 0.94) {
        loadedTons = 32.0
        tankerPose = { cadX: WB_OUT.cadX, cadY: WB_OUT.cadY, headingDeg: WB_OUT_HEADING }
      } else {
        loadedTons = 32.0
        tankerPose = samplePrecomputedRouteAtDist(
          BLUE_WBOUT_TO_EAST_GATE_ROUTE,
          easeInOut((t - 0.94) / 0.06) * BLUE_WBOUT_TO_EAST_GATE_ROUTE.totalLength,
        )
      }

      const tankerElev = computeTankerElevation(tankerPose.cadX, tankerPose.cadY)
      if (!replayMode) {
        if (t < 0.42) {
          this.runtime.trackPoint?.(null)
          this.runtime.focusPoint?.({
            tag: 'bulk-6a-silo09-load-closeup',
            cadX: activeSilo.cadX,
            cadY: activeSilo.cadY + 1.2,
            cadZ: 3.5,
            radius: 14,
            headingDeg: 156,
            pitchDeg: -16,
            range: 38,
            durationSec: 0.65,
          })
        } else {
          const pullP = easeInOut(clamp01((t - 0.42) / 0.12))
          this.runtime.trackPoint?.({
            tag: 'bulk-6b-tanker-exit-follow',
            cadX: tankerPose.cadX,
            cadY: tankerPose.cadY,
            cadZ: tankerElev + 2.6,
            headingDeg: lerp(156, 228, pullP),
            pitchDeg: lerp(-16, -43, pullP),
            range: lerp(38, 240, pullP),
            smoothing: 0.36,
          })
        }
      }

      const exitBadge =
        t < 0.42
          ? null
          : {
              cadX: tankerPose.cadX,
              cadY: tankerPose.cadY,
              cadZ: tankerElev,
              text:
                t < 0.52
                  ? `粉煤灰罐车 B项·88219 · 满载 32t 正向北出 ${activeSilo.id}`
                  : t < 0.68
                    ? '粉煤灰罐车 B项·88219 · 仓群东端北上汇入主干道南幅'
                    : t < 0.86
                      ? '粉煤灰罐车 B项·88219 · 南绕机电仓库前往出口复磅'
                      : t < 0.94
                        ? '粉煤灰罐车 B项·88219 · WB-TRUCK-01 复磅停稳 (46.2t)'
                        : '粉煤灰罐车 B项·88219 · 东大门南幅靠右离场 ✓',
            }

      this.runtime.setProcessHighlight({
        suctionPipeActive: false,
        dustReturnActive: false,
        beltConveyorActive: false,
        elevatorActive: false,
        airSlideActive: false,
        activeSiloId: t < 0.42 ? activeSilo.id : null,
        spoutActive: spoutPouring,
        spoutX: activeSilo.cadX,
        spoutY: activeSilo.cadY,
        antiCollisionActive: false,
        laserFromPos: null,
        laserTargetPos: null,
        fenceActive: false,
        underSiloFenceActive: t < 0.44,
        underSiloFencePos: { cadX: activeSilo.cadX, cadY: activeSilo.cadY },
        underSiloFenceText:
          t < 0.10
            ? `${activeLoaderId} 散装头下落密封对接罐口…`
            : t < 0.34
              ? `定量散装中：${loadedTons.toFixed(1)} / 32.0 t（除尘负压回收）`
              : '32.0 t 满料停机 · 底阀关闭复核 ✓ · 散装头回升',
        wbInText: '',
        wbOutText:
          t >= 0.82
            ? t < 0.86
              ? 'WB-TRUCK-01 重车缓速上磅中…'
              : t < 0.92
                ? 'WB-TRUCK-01 停稳复磅计量中（毛重核验）…'
                : 'WB-TRUCK-01 复磅完成 · 46.2 t（净装 32.0 t ✓）'
            : '',
        bayWarningPos: null,
        bayWarningText: '',
        activeVehicleBadge: exitBadge,
      })
    }

    this.positionBulkGantriesSafely(activeGantryId, crPose)
    this.runtime.setTipperPose(activeTipperId, tpPose)
    this.runtime.setLoaderPose(activeLoaderId, {
      cadX: activeSilo.cadX,
      cadY: activeSilo.cadY,
      spoutHeight: step.id === 'bulk-6-silo-load-and-weigh-out' ? lerp(5.5, 4.15, spoutNorm) : 5.5,
      active: spoutPouring,
      loadedTons,
      targetTons: 32.0,
    })

    this.syncEightCarBulkTrain(wagonShiftX + (waitX - TIPPER_WAIT_X))

    const tankerZ = computeTankerElevation(tankerPose.cadX, tankerPose.cadY)
    this.runtime.setVehiclePose('TRUCK-TANK-01', tankerPose, tankerZ)
    this.runtime.setVehiclePose('TRUCK-FLAT-01', FLATBED_STANDBY_STAGING, 0.06)

    // Sync active 20ft container across flatcar East slot / crane / West-lower front hinge forward-tilting tipper!
    if (containerMode === 'crane') {
      this.runtime.setVehiclePose(
        'CONT-BULK-01',
        { cadX: crPose.gantryX, cadY: crPose.gantryY + crPose.trolleyOffset, headingDeg: 0 },
        crPose.hoistHeight - 2.6,
        0,
        0,
      )
    } else if (containerMode === 'tipper') {
      const rad = (tpPose.tiltDeg * Math.PI) / 180
      const pivX = tpPose.cadX - 3.029
      const vibJitterX = tpPose.vibrating ? Math.sin(performance.now() * 0.055) * 0.03 : 0
      const vibJitterZ = tpPose.vibrating ? Math.cos(performance.now() * 0.07) * 0.025 : 0
      const contCadX = pivX + 3.029 * Math.cos(rad) - 0.04 * Math.sin(rad) + vibJitterX
      const contCadY = tpPose.cadY
      const contZ = 1.76 + 3.029 * Math.sin(rad) + 0.04 * Math.cos(rad) + vibJitterZ
      this.runtime.setVehiclePose(
        'CONT-BULK-01',
        { cadX: contCadX, cadY: contCadY, headingDeg: 0 },
        contZ,
        0,
        tpPose.tiltDeg,
      )
    } else {
      this.runtime.setVehiclePose(
        'CONT-BULK-01',
        { cadX: waitX + wagonShiftX, cadY: TRACK_H2_Y, headingDeg: 0 },
        1.70,
        0,
        0,
      )
    }

    this.runtime.requestRender()
  }

  private emitState(localProgress: number) {
    const step = BULK_PROCESS_STEPS[this.stepIndex]
    const total = BULK_PROCESS_STEPS.length
    const progress = this.completed
      ? 100
      : Math.round(((this.stepIndex + localProgress) / total) * 100)
    const payloadTons =
      step.id === 'bulk-1-train-and-crane-drop'
        ? localProgress >= 0.46 && localProgress <= 0.90
          ? 35.0
          : 0
        : step.id === 'bulk-2-tipper-rail-and-clamp' || step.id === 'bulk-3-tip-bellows-belt-silo'
          ? 35.0
          : step.id === 'bulk-4-close-return-rail-crane'
            ? 3.8
            : step.id === 'bulk-6-silo-load-and-weigh-out'
              ? Number((clamp01((localProgress - 0.10) / 0.24) * 32.0).toFixed(1))
              : 0

    this.onChange({
      processKind: 'bulk',
      running: this.running,
      completed: this.completed,
      stepIndex: this.stepIndex,
      phaseIndex: step.phaseIndex,
      stepCount: total,
      title: step.title,
      narration: step.narration,
      progress,
      payloadTons,
      safetyDistanceM: Number(lerp(step.safetyDistanceM[0], step.safetyDistanceM[1], localProgress).toFixed(1)),
      interlockChecks: step.interlocks,
    })
  }
}
