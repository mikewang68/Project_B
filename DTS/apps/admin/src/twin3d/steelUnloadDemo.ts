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
import type { BridgeCranePose, CranePose } from './models/buildEquipment'
import type { VehiclePose } from './vehicleAnimator'
import type { CameraPresetId } from './cameraPresets'

export type { ProcessDemoState as DemoViewState }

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

function followPolyline(points: Array<[number, number]>, u: number, fallbackHeading = 0): VehiclePose {
  if (points.length === 0) return { cadX: 0, cadY: 0, headingDeg: fallbackHeading }
  if (points.length === 1) return { cadX: points[0][0], cadY: points[0][1], headingDeg: fallbackHeading }
  const t = clamp01(u)
  const lengths: number[] = []
  let total = 0
  for (let i = 0; i < points.length - 1; i++) {
    const d = Math.hypot(points[i + 1][0] - points[i][0], points[i + 1][1] - points[i][1])
    lengths.push(d)
    total += d
  }
  if (total < 1e-4) {
    const last = points[points.length - 1]
    return { cadX: last[0], cadY: last[1], headingDeg: fallbackHeading }
  }
  let targetDist = t * total
  for (let i = 0; i < lengths.length; i++) {
    const segLen = lengths[i]
    if (targetDist <= segLen || i === lengths.length - 1) {
      const localU = segLen > 1e-4 ? clamp01(targetDist / segLen) : 1
      const [ax, ay] = points[i]
      const [bx, by] = points[i + 1]
      const dx = bx - ax
      const dy = by - ay
      return {
        cadX: lerp(ax, bx, localU),
        cadY: lerp(ay, by, localU),
        headingDeg: Math.hypot(dx, dy) > 0.05 ? (Math.atan2(-dy, dx) * 180) / Math.PI : fallbackHeading,
      }
    }
    targetDist -= segLen
  }
  const last = points[points.length - 1]
  return { cadX: last[0], cadY: last[1], headingDeg: fallbackHeading }
}

function computeFlatbedElevation(x: number, y: number): number {
  return computeSiteVehicleElevation(x, y, 'flatbed')
}

interface SteelStep {
  id:
    | 'steel-arrival'
    | 'steel-gantry-to-apron'
    | 'steel-bridge-inbound'
    | 'steel-truck-enter-wide'
    | 'steel-load-and-exit-wide'
  phaseIndex: number
  title: string
  narration: string
  durationMs: number
  camera: CameraPresetId
  craneStatus: EquipmentDef['status']
  bridgeStatus: EquipmentDef['status']
  opProgress: [number, number]
  opStatus: 'running' | 'queued' | 'done' | 'warning'
  bayTons: [number, number]
  safetyDistanceM: [number, number]
  interlocks: InterlockChecklistItem[]
  alert?: Omit<AlertItem, 'time' | 'handled'>
}

const CR02 = SITE_LAYOUT_V4.rebar.gantries[1]
const BAY03 = SITE_LAYOUT_V4.rebar.bays[2]
const BAY07 = SITE_LAYOUT_V4.rebar.bays[6]
const TRACK_H4_Y = SITE_LAYOUT_V4.rebar.tracks[0].cadY
const APRON_TARGET_Y = SITE_LAYOUT_V4.rebar.transferApronY[0] + 5.2 // 1668.245
const TRUCK_LOAD_Y = SITE_LAYOUT_V4.rebar.truckLoadingY // 1725.0 (exact CAD internal road centerline)
const WB_IN = SITE_LAYOUT_V4.weighbridges[1]
const WB_OUT = SITE_LAYOUT_V4.weighbridges[0]

// Dedicated Empty Demo Drop Slot inside Bay 07 / Bay 03 matching exact warehouse stack grid (2-col sx=±6.5, 4-row Y=1682.5..1709.5)
const STACK_OFFSET_X = 6.5
const BC_STACK_Y = 1709.5
const RAIL_TOP_Z = 0.39
const WAGON_PITCH = 16.36
const LOCO_COUPLE_GAP = 18.73
const CARGO_ON_WAGON_Z = 2.16 // flush on open rail flatcar timber bolsters at RAIL_TOP_Z = 0.39m
const CARGO_ON_APRON_Z = 0.50 // flush on handover pad (+0.09 + 0.38)
const CARGO_ON_SLOT_Z = 0.62 // flush on warehouse dunnage sleepers (+0.24 + 0.38)

const WB_IN_HEADING = 180 - (WB_IN.angleDeg ?? 10.95)
const WB_OUT_HEADING = -(WB_OUT.angleDeg ?? 59.0)
const WB_IN_COS = Math.cos(((WB_IN.angleDeg ?? 10.95) * Math.PI) / 180)
const WB_IN_SIN = Math.sin(((WB_IN.angleDeg ?? 10.95) * Math.PI) / 180)
const WB_IN_EAST_PT: [number, number] = [WB_IN.cadX + 14.0 * WB_IN_COS, WB_IN.cadY + 14.0 * WB_IN_SIN]
const WB_IN_WEST_PT: [number, number] = [WB_IN.cadX - 14.0 * WB_IN_COS, WB_IN.cadY - 14.0 * WB_IN_SIN]

const WB_OUT_COS = Math.cos(((WB_OUT.angleDeg ?? 59.0) * Math.PI) / 180)
const WB_OUT_SIN = Math.sin(((WB_OUT.angleDeg ?? 59.0) * Math.PI) / 180)
const WB_OUT_SW_PT: [number, number] = [WB_OUT.cadX - 14.0 * WB_OUT_COS, WB_OUT.cadY - 14.0 * WB_OUT_SIN]
const WB_OUT_NE_PT: [number, number] = [WB_OUT.cadX + 14.0 * WB_OUT_COS, WB_OUT.cadY + 14.0 * WB_OUT_SIN]

export type SteelSubMode = 'rebar_magnet' | 'coil_chook'

const CR_HOME: CranePose = {
  gantryX: CR02.cadX,
  gantryY: CR02.cadY,
  trolleyOffset: 0,
  hoistHeight: 16.0,
  payloadTons: 0,
}

const CR_TROLLEY_TRACK_OFFSET = TRACK_H4_Y - CR02.cadY
const CR_TROLLEY_APRON_OFFSET = APRON_TARGET_Y - CR02.cadY

const BC_HOME: BridgeCranePose = {
  cadX: BAY07.cadX,
  bridgeY: BAY07.bridgeParkY,
  trolleyOffsetX: 0,
  hoistHeight: 9.5,
  payloadTons: 0,
}

const BC03_HOME: BridgeCranePose = {
  cadX: BAY03.cadX,
  bridgeY: BAY03.bridgeParkY,
  trolleyOffsetX: 0,
  hoistHeight: 9.5,
  payloadTons: 0,
}

const BC_APRON_Y = APRON_TARGET_Y
const WAGON_START_OFFSET_X = -76
const TRUCK_STANDBY_STAGING: VehiclePose = { cadX: 4608.0, cadY: 1631.6, headingDeg: 180 }
const TANKER_STANDBY_STAGING: VehiclePose = { cadX: SITE_LAYOUT_V4.ash.silos[8].cadX, cadY: SITE_LAYOUT_V4.ash.silos[8].cadY + 1.65, headingDeg: -90 }

export const STEEL_UNLOAD_STEPS: SteelStep[] = [
  {
    id: 'steel-arrival',
    phaseIndex: 0,
    title: '1. 东风4D双司机室机车牵引 7节露天钢材专列进站 · 40t门吊直抓对位',
    narration:
      '东风4D双司机室内燃机车牵引 7 节标准连挂（16.36m 车距，Z=0.39m 轨面零悬空）露天铁路平车满载捆扎钢材沿货4股道缓速进站停稳，完成车号核验；CR-02 40t 门吊纯垂向下放吊具对准第 4 节主作业平车准备起吊。',
    durationMs: 20000,
    camera: 'steel',
    craneStatus: 'ok',
    bridgeStatus: 'standby',
    opProgress: [0, 18],
    opStatus: 'running',
    bayTons: [14200, 14200],
    safetyDistanceM: [36.0, 29.4],
    interlocks: [
      { label: '东风4D双司机室机车 + 7节露天平车标准连挂进站停稳（零脱钩零悬空）', passed: true },
      { label: '钢材直置露天平车枕木上，CR-02 专用吊具纯垂向对位', passed: true },
      { label: '跨间激光防碰撞测距系统在线联锁就绪', passed: true },
    ],
  },
  {
    id: 'steel-gantry-to-apron',
    phaseIndex: 1,
    title: '2. 40t 门吊高位起升越梁 · 缓缓垂直下放月台卸货区 · 空钩升顶退回',
    narration:
      '严格遵循 CAD《钢筋钢材仓库与门式起重机联合吊装位置关系示意图》：CR-02 先纯+Z 将钢材垂直吊至最高安全净空（19.4m，高出 13.0m 仓库外伸桥吊横梁与端柱近 5m）→ 高位纯+Y 水平越梁至月台正上方（Y=1668.25m）→ 纯-Z 缓缓垂直下放落稳月台（±0.000）→ 解锁后空钩先纯+Z 升回 19.4m 最高位再纯-Y 退回铁路安全域，全程零撞梁、零穿模；室内桥吊 BC-07 保持在库内安全位待命！',
    durationMs: 26000,
    camera: 'gantry',
    craneStatus: 'ok',
    bridgeStatus: 'standby',
    opProgress: [18, 42],
    opStatus: 'running',
    bayTons: [14200, 14200],
    safetyDistanceM: [26.0, 24.5],
    interlocks: [
      { label: '纯+Z 起吊至 19.4m 最高净空 → 高位纯+Y 安全越过 13m 仓库外伸横梁', passed: true },
      { label: '对准 ±0.000 月台卸货区 → 纯-Z 缓缓垂直下放落稳垫木', passed: true },
      { label: '空钩先纯+Z 升回 19.4m 再纯-Y 退回安全域 + BC-07 库内联锁待命', passed: true },
    ],
  },
  {
    id: 'steel-bridge-inbound',
    phaseIndex: 2,
    title: '3. 联锁解除 · 20t 液压抱爪桥吊沿外伸梁张爪接驳 · 抱紧抓取入 07 跨空位',
    narration:
      '门吊升顶退回释放联锁后，BC-07 沿月台外伸桥吊轨道梁（Y: 1694→1668.25m）张开六组液压抱爪平稳驶出仓库南门 → 纯-Z 下放抱爪包络钢材捆 → 液压油缸驱动前后六爪同步合拢抱紧抓取 → 纯+Z 起升至 6.4m 越垛安全高度 → 纯+Y 平稳入库至第 4 排 → 小车纯+X 横移对准 07 跨专用演示空位 → 纯-Z 落稳枕木并张爪释放！',
    durationMs: 26000,
    camera: 'rebar',
    craneStatus: 'standby',
    bridgeStatus: 'ok',
    opProgress: [42, 66],
    opStatus: 'running',
    bayTons: [14200, 14950],
    safetyDistanceM: [24.0, 28.5],
    interlocks: [
      { label: 'BC-07 张开液压抱爪沿月台外伸轨道梁驶出对位（零脱轨、零撞梁）', passed: true },
      { label: '前后六爪液压同步合拢抱紧抓取 → 6.4m 高位越垛入 07 跨空位松爪释放', passed: true },
      { label: 'RFID 自动绑定 07 跨专用库位并实时同步 S2-WMS 库存台账', passed: true },
    ],
  },
  {
    id: 'steel-truck-enter-wide',
    phaseIndex: 3,
    title: '4. 黄色钢材单向流线跟拍：靠右入站过初磅 → 库北外道西行 → 西北角掉头西门入库',
    narration:
      '大广角镜头锁定六轴重型平板车（B项·63052）执行黄色标准流线：东大门北侧靠右车道进站 → WB-TRUCK-02 停稳初磅 16.4t → 主干道北幅西行经东北斜坡转入钢筋库北侧外环道路（Y=1747.0）西行 → 在钢筋库西北角掉头由西门驶入库内通道（Y=1725.0）向东行驶停靠装车位！',
    durationMs: 32000,
    camera: 'weighbridge',
    craneStatus: 'standby',
    bridgeStatus: 'standby',
    opProgress: [66, 80],
    opStatus: 'running',
    bayTons: [14950, 14950],
    safetyDistanceM: [26.0, 24.5],
    interlocks: [
      { label: '东大门靠右进站 → WB-TRUCK-02 初磅 16.4t → 库北外道单向西行', passed: true },
      { label: '西北角掉头由钢筋库西门入库 → 向东穿行对位装车位（零逆行冲突）', passed: true },
      { label: '装车位停稳 + 电子围栏闭锁 → 平滑推近装货特写', passed: true },
    ],
  },
  {
    id: 'steel-load-and-exit-wide',
    phaseIndex: 4,
    title: '5. 桥吊液压抱爪抓取装车特写 · 东门驶出 → 南绕机电仓库 → 过出口磅离场',
    narration:
      '特写聚焦室内桥吊张爪下放包络钢材捆、六爪合拢抱紧抓起后平移对准东向平板车鞍座，缓降落稳并张开抱爪释放退让；装车完毕后镜头平滑拉远，平板车顺向直出钢筋库东门，经东南斜坡汇入主干道南幅东行，在停车场西侧南折绕行机电仓库南侧道路，经 +59° 出口地磅 WB-TRUCK-01 完成 38.4t 复磅后沿东门南侧车道靠右出厂！',
    durationMs: 42000,
    camera: 'rebar',
    craneStatus: 'standby',
    bridgeStatus: 'ok',
    opProgress: [80, 100],
    opStatus: 'done',
    bayTons: [14950, 16500],
    safetyDistanceM: [12.8, 11.4],
    interlocks: [
      { label: '室内桥吊液压抱爪合拢抓取 → 精准落位东向平板车鞍座张爪释放', passed: true },
      { label: '直出钢筋库东门 → 主干道南幅东行 → 南绕机电仓库标准出站流线', passed: true },
      { label: 'WB-TRUCK-01 停稳复磅 38.4 t（净重 22.0 t）→ 东大门靠右离场', passed: true },
    ],
    alert: {
      id: 'DEMO-REBAR-BAY-07',
      level: 'critical',
      targetId: 'CR-02',
      targetName: '2# 40t 钢材门吊 · 07跨交接区',
      message:
        '跨间联合吊装交接等待：CR-02 与室内桥吊防撞间距 11.4m（低于 15m 阈值）且 07 跨库存达 82.5%（16,500t），请核查厂家 PLC 状态及关联视频后转 S1 装卸工艺管理系统处置。',
      interlockReceipt: {
        sourceSystem: 'S4-SCS',
        safetyDistanceM: 11.4,
        actions: ['声光报警', '大屏弹窗', '查看厂家状态及视频', '转S1装卸工艺管理处置'],
      },
    },
  },
]

export class SteelUnloadDemoController implements ProcessControllerHandle {
  readonly kind = 'steel' as const
  private readonly runtime: UnifiedProcessRuntime
  private readonly onChange: (state: ProcessDemoState) => void
  private rafId: number | null = null
  private stepIndex = 0
  private elapsedMs = 0
  private lastTick = 0
  private lastEmitAt = 0
  private running = false
  private completed = false
  private subMode: SteelSubMode = 'rebar_magnet'
  private singleStep = false
  private lastReplayGantryId: string = 'CR-02'
  private lastReplayBcId: string = 'BC-07'

  constructor(
    runtime: UnifiedProcessRuntime,
    onChange: (state: ProcessDemoState) => void,
    subMode: SteelSubMode = 'rebar_magnet',
  ) {
    this.runtime = runtime
    this.onChange = onChange
    this.subMode = subMode
  }

  setSingleStep(enabled: boolean) {
    this.singleStep = enabled
  }

  setSubMode(mode: SteelSubMode) {
    if (this.subMode === mode) return
    this.subMode = mode
    this.reset()
  }

  getSubMode(): SteelSubMode {
    return this.subMode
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
    const currentStep = STEEL_UNLOAD_STEPS[this.stepIndex]
    if (this.elapsedMs >= currentStep.durationMs) {
      if (this.stepIndex < STEEL_UNLOAD_STEPS.length - 1) {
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
    const step = STEEL_UNLOAD_STEPS[this.stepIndex]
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
    const step = STEEL_UNLOAD_STEPS[this.stepIndex]
    this.emitState(step ? Math.min(1, this.elapsedMs / step.durationMs) : 0)
  }

  private syncThreeCarSteelTrain(centerX: number) {
    // Move ALL 7 tightly coupled open flatcars + front DF4D double-cab locomotive together on 货4 (Z=0.39m) -> ZERO clipping!
    for (let i = 0; i < 7; i++) {
      this.runtime.setVehiclePose(
        `WAGON-FLAT-0${i + 1}`,
        { cadX: centerX + (i - 3) * WAGON_PITCH, cadY: TRACK_H4_Y, headingDeg: 0 },
        RAIL_TOP_Z,
      )
    }
    this.runtime.setVehiclePose(
      'LOCO-STEEL-01',
      { cadX: centerX + 3 * WAGON_PITCH + LOCO_COUPLE_GAP, cadY: TRACK_H4_Y, headingDeg: 0 },
      RAIL_TOP_Z,
    )
  }

  private syncActiveSteelCargo(pose: VehiclePose, heightZ: number) {
    const isCoil = this.subMode === 'coil_chook'
    this.runtime.setActorVisible('CARGO-STEEL-ACTIVE', !isCoil)
    this.runtime.setActorVisible('CARGO-COIL-ACTIVE', isCoil)
    this.runtime.setVehiclePose(isCoil ? 'CARGO-COIL-ACTIVE' : 'CARGO-STEEL-ACTIVE', pose, heightZ)
  }

  private resetSceneBaseline() {
    this.runtime.trackPoint?.(null)
    this.runtime.clearAlerts()
    this.runtime.setDeviceStatus('CR-01', 'standby')
    this.runtime.setDeviceStatus('CR-02', 'standby')
    this.runtime.setDeviceStatus('CR-03', 'standby')
    this.runtime.setDeviceStatus('BC-03', 'standby')
    this.runtime.setDeviceStatus('BC-07', 'standby')
    this.runtime.setStockyardQuantity('CARGO-01', 14200)
    this.runtime.setOperationState('OP-240801', 0, 'queued')
    const bayX = this.subMode === 'coil_chook' ? BAY03.cadX : BAY07.cadX
    this.syncThreeCarSteelTrain(bayX + WAGON_START_OFFSET_X)
    this.runtime.setVehiclePose('TRUCK-FLAT-01', TRUCK_STANDBY_STAGING, -0.14)
    this.runtime.setVehiclePose('TRUCK-TANK-01', TANKER_STANDBY_STAGING, 0.0)
    this.syncActiveSteelCargo({ cadX: bayX + WAGON_START_OFFSET_X, cadY: TRACK_H4_Y, headingDeg: 0 }, CARGO_ON_WAGON_Z)
    this.runtime.setCranePose('CR-02', { ...CR_HOME, gantryX: bayX })
    this.runtime.setBridgeCranePose('BC-03', BC03_HOME)
    this.runtime.setBridgeCranePose('BC-07', BC_HOME)
    this.runtime.setProcessHighlight({
      suctionPipeActive: false,
      beltConveyorActive: false,
      antiCollisionActive: false,
      elevatorActive: false,
      airSlideActive: false,
      spoutActive: false,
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
    const target = Math.max(0, Math.min(STEEL_UNLOAD_STEPS.length - 1, Math.floor(stepIndex)))
    this.stepIndex = target
    this.elapsedMs = 0
    this.completed = false
    this.resetSceneBaseline()
    const step = STEEL_UNLOAD_STEPS[target]
    if (autoPlay) {
      this.apply(step, 0)
      this.running = true
      this.lastTick = performance.now()
      this.lastEmitAt = 0
      this.emitState(0)
      this.scheduleNextFrame()
    } else {
      const previewT =
        step.id === 'steel-bridge-inbound'
          ? 0.88
          : step.id === 'steel-truck-enter-wide'
            ? 0.22
            : step.id === 'steel-load-and-exit-wide'
              ? 0.34
              : 0.50
      this.elapsedMs = Math.round(step.durationMs * previewT)
      this.apply(step, previewT)
      this.emitState(previewT)
    }
  }

  /**
   * 供 TaskID 历史回放播放器调用的高性能无副作用渲染方法：
   * 按目标骨架阶段、归一化进度与日志解析出的真实设备上下文（replayActors）直接渲染对应门吊/桥吊与吊物姿态，
   * 不启动 rAF，不重复触发默认 demo 告警；replayMode=true 时保留用户总图自由缩放。
   */
  renderAt(
    stepIndex: number,
    fraction: number,
    options?: { replayMode?: boolean; replayActors?: ReplayActorsContext },
  ) {
    this.cancelScheduledFrame()
    this.running = false
    const target = Math.max(0, Math.min(STEEL_UNLOAD_STEPS.length - 1, Math.floor(stepIndex)))
    const t = clamp01(fraction)
    const replayMode = Boolean(options?.replayMode)
    const stepChanged = this.stepIndex !== target || this.elapsedMs === 0
    this.stepIndex = target
    const step = STEEL_UNLOAD_STEPS[target]
    this.elapsedMs = Math.round(step.durationMs * t)
    this.completed = target === STEEL_UNLOAD_STEPS.length - 1 && t >= 1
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
    this.jumpToStep(Math.min(STEEL_UNLOAD_STEPS.length - 1, this.stepIndex + 1), autoPlay)
  }

  destroy() {
    this.reset()
  }

  private tick() {
    if (!this.running) return
    const now = performance.now()
    this.elapsedMs += Math.min(now - this.lastTick, 350)
    this.lastTick = now
    const step = STEEL_UNLOAD_STEPS[this.stepIndex]
    const t = Math.min(this.elapsedMs / step.durationMs, 1)
    this.apply(step, t)

    if (t >= 1) {
      if (step.alert) this.runtime.addAlert(step.alert)
      if (this.stepIndex === STEEL_UNLOAD_STEPS.length - 1) {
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

  private resolveSteelActors(replayActors?: ReplayActorsContext) {
    const defaultBay = this.subMode === 'coil_chook' ? BAY03 : BAY07
    if (!replayActors) {
      return {
        activeGantryId: 'CR-02' as const,
        activeGantrySpec: CR02,
        activeBay: defaultBay,
        activeBcId: defaultBay.bridgeCraneId,
        useChook: this.subMode === 'coil_chook',
      }
    }
    const rawBayIdx = Math.max(1, Math.min(SITE_LAYOUT_V4.rebar.bays.length, Math.floor(replayActors.bayIndex || 7)))
    const bayByBridge = SITE_LAYOUT_V4.rebar.bays.find((b) => b.bridgeCraneId === replayActors.bridgeId)
    const activeBay = bayByBridge ?? SITE_LAYOUT_V4.rebar.bays[rawBayIdx - 1] ?? defaultBay
    const activeGantryId: 'CR-01' | 'CR-02' | 'CR-03' =
      replayActors.gantryId === 'CR-01' || replayActors.gantryId === 'CR-03' ? replayActors.gantryId : 'CR-02'
    const activeGantrySpec =
      SITE_LAYOUT_V4.rebar.gantries.find((g) => g.id === activeGantryId) ?? CR02
    return {
      activeGantryId,
      activeGantrySpec,
      activeBay,
      activeBcId: activeBay.bridgeCraneId,
      useChook: activeBay.bridgeType === 'chook_32t',
    }
  }

  /**
   * 驱动目标门吊前先按同轨西→东顺序让位相邻门吊（保持 ≥30m 安全中心距，满足 sceneGeometryGuard 22m 硬下限），
   * 避免 CR-01/CR-02/CR-03 任一动态绑定到目标跨时被同轨顺序钳位卡住或穿模。
   */
  private positionSteelGantriesSafely(activeGantryId: 'CR-01' | 'CR-02' | 'CR-03', activePose: CranePose) {
    const gantries = SITE_LAYOUT_V4.rebar.gantries
    const runway = SITE_LAYOUT_V4.rebar.craneRunway
    const safeMin = runway.minX + 10.0
    const safeMax = runway.maxX - 10.0
    const clearGap = 30.0
    const cr1Home = gantries[0]
    const cr2Home = gantries[1]
    const cr3Home = gantries[2]

    if (activeGantryId === 'CR-01') {
      const targetX = Math.max(safeMin, Math.min(safeMax - clearGap * 2, activePose.gantryX))
      const cr2X = Math.min(safeMax - clearGap, Math.max(cr2Home.cadX, targetX + clearGap))
      const cr3X = Math.min(safeMax, Math.max(cr3Home.cadX, cr2X + clearGap))
      // 先外后内更新，确保相邻门吊实时位置满足 clampGantryPose 顺序
      this.runtime.setCranePose('CR-03', { ...CR_HOME, gantryX: cr3X, gantryY: cr3Home.cadY })
      this.runtime.setCranePose('CR-02', { ...CR_HOME, gantryX: cr2X, gantryY: cr2Home.cadY })
      this.runtime.setCranePose('CR-01', { ...activePose, gantryX: targetX, gantryY: cr1Home.cadY })
      return
    }
    if (activeGantryId === 'CR-03') {
      const targetX = Math.max(safeMin + clearGap * 2, Math.min(safeMax, activePose.gantryX))
      const cr2X = Math.max(safeMin + clearGap, Math.min(cr2Home.cadX, targetX - clearGap))
      const cr1X = Math.max(safeMin, Math.min(cr1Home.cadX, cr2X - clearGap))
      this.runtime.setCranePose('CR-01', { ...CR_HOME, gantryX: cr1X, gantryY: cr1Home.cadY })
      this.runtime.setCranePose('CR-02', { ...CR_HOME, gantryX: cr2X, gantryY: cr2Home.cadY })
      this.runtime.setCranePose('CR-03', { ...activePose, gantryX: targetX, gantryY: cr3Home.cadY })
      return
    }
    const targetX = Math.max(safeMin + clearGap, Math.min(safeMax - clearGap, activePose.gantryX))
    const cr1X = Math.max(safeMin, Math.min(cr1Home.cadX, targetX - clearGap))
    const cr3X = Math.min(safeMax, Math.max(cr3Home.cadX, targetX + clearGap))
    this.runtime.setCranePose('CR-01', { ...CR_HOME, gantryX: cr1X, gantryY: cr1Home.cadY })
    this.runtime.setCranePose('CR-03', { ...CR_HOME, gantryX: cr3X, gantryY: cr3Home.cadY })
    this.runtime.setCranePose('CR-02', { ...activePose, gantryX: targetX, gantryY: cr2Home.cadY })
  }

  private apply(step: SteelStep, t: number, replayMode = false, replayActors?: ReplayActorsContext) {
    const { activeGantryId, activeGantrySpec, activeBay, activeBcId, useChook } = this.resolveSteelActors(replayActors)
    const bayNumStr = String(activeBay.bayIndex).padStart(2, '0')
    const activePayload = useChook ? 31.2 : 22.0
    const inboundPayload = useChook ? 29.6 : 19.2
    const grabOffsetZ = useChook ? 1.0 : 0.68
    const grabApronHoistZ = CARGO_ON_APRON_Z + grabOffsetZ
    const grabSlotHoistZ = CARGO_ON_SLOT_Z + grabOffsetZ
    const grabTruckHoistZ = 2.08 + grabOffsetZ

    // 若回放切换了不同任务/设备，先把上一任务驱动过的门吊与桥吊复位回停泊位
    if (this.lastReplayBcId && this.lastReplayBcId !== activeBcId) {
      const prevBay = SITE_LAYOUT_V4.rebar.bays.find((b) => b.bridgeCraneId === this.lastReplayBcId)
      if (prevBay) {
        this.runtime.setDeviceStatus(this.lastReplayBcId, 'standby')
        this.runtime.setBridgeCranePose(this.lastReplayBcId, {
          cadX: prevBay.cadX,
          bridgeY: prevBay.bridgeParkY,
          trolleyOffsetX: 0,
          hoistHeight: 9.5,
          payloadTons: 0,
        })
      }
    }
    if (this.lastReplayGantryId && this.lastReplayGantryId !== activeGantryId) {
      this.runtime.setDeviceStatus(this.lastReplayGantryId, 'standby')
    }
    this.lastReplayGantryId = activeGantryId
    this.lastReplayBcId = activeBcId

    // Dedicated active Bay empty slot coordinates & aligned EASTBOUND truck park X (West portal entry -> East portal exit!)
    const stackCadX = activeBay.cadX + STACK_OFFSET_X
    // Truck faces EAST (headingDeg = 0°), rear flatbed center is at truckX - 1.9 => truckParkX = stackCadX + 1.9!
    const truckParkX = stackCadX + 1.9
    const truckDockedPose: VehiclePose = { cadX: truckParkX, cadY: TRUCK_LOAD_Y, headingDeg: 0 }

    for (const gid of ['CR-01', 'CR-02', 'CR-03'] as const) {
      this.runtime.setDeviceStatus(gid, gid === activeGantryId ? step.craneStatus : 'standby')
    }
    this.runtime.setDeviceStatus(activeBcId, step.bridgeStatus)
    this.runtime.setStockyardQuantity('CARGO-01', Math.round(lerp(step.bayTons[0], step.bayTons[1], t)))
    this.runtime.setOperationState(
      'OP-240801',
      Math.round(lerp(step.opProgress[0], step.opProgress[1], t)),
      t >= 1 ? step.opStatus : 'running',
    )

    let trainCenterX = activeBay.cadX
    let crPose: CranePose = { ...CR_HOME, gantryX: activeBay.cadX, gantryY: activeGantrySpec.cadY }
    let bcPose: BridgeCranePose = {
      cadX: activeBay.cadX,
      bridgeY: activeBay.bridgeParkY,
      trolleyOffsetX: 0,
      hoistHeight: 9.0,
      payloadTons: 0,
    }
    let truckPose: VehiclePose = TRUCK_STANDBY_STAGING
    let cargoPose: VehiclePose = { cadX: activeBay.cadX, cadY: TRACK_H4_Y, headingDeg: 0 }
    let cargoZ = CARGO_ON_WAGON_Z

    const gapDist = lerp(step.safetyDistanceM[0], step.safetyDistanceM[1], t)

    if (step.id === 'steel-arrival') {
      // NO CONTAINER! 3 coupled open flatcars carry bundled rebar directly on open timber bolsters (ZERO static flatcar clipping!)
      // 0.00..0.64: Smooth slow deceleration of 3-car open steel train along 货4 (-92m -> 0)
      // 0.64..0.88: CR-02 pure -Z lowers magnet spreader straight onto open steel bundle on WAGON-FLAT-02
      // 0.88..1.00: Energize magnet & lock check ready to lift
      if (t < 0.64) {
        const p = easeOutCubic(t / 0.64)
        trainCenterX = activeBay.cadX + lerp(WAGON_START_OFFSET_X, 0, p)
        crPose = {
          gantryX: activeBay.cadX,
          gantryY: CR02.cadY,
          trolleyOffset: CR_TROLLEY_TRACK_OFFSET,
          hoistHeight: 13.5,
          payloadTons: 0,
        }
      } else if (t < 0.88) {
        const p = easeInOut((t - 0.64) / 0.24)
        trainCenterX = activeBay.cadX
        crPose = {
          gantryX: activeBay.cadX,
          gantryY: CR02.cadY,
          trolleyOffset: CR_TROLLEY_TRACK_OFFSET,
          hoistHeight: lerp(13.5, 3.12, p),
          payloadTons: 0,
        }
      } else {
        trainCenterX = activeBay.cadX
        crPose = {
          gantryX: activeBay.cadX,
          gantryY: CR02.cadY,
          trolleyOffset: CR_TROLLEY_TRACK_OFFSET,
          hoistHeight: 3.12,
          payloadTons: 28.5,
        }
      }

      cargoPose = { cadX: trainCenterX, cadY: TRACK_H4_Y, headingDeg: 0 }
      cargoZ = CARGO_ON_WAGON_Z

      if (!replayMode) {
        this.runtime.trackPoint?.(null)
        this.runtime.focusPoint?.({
          tag: t < 0.64 ? 'steel-1a-open-train-in' : 'steel-1b-gantry-direct-grab',
          cadX: t < 0.64 ? activeBay.cadX - 20 : activeBay.cadX,
          cadY: 1650,
          cadZ: 4.5,
          radius: 34,
          headingDeg: t < 0.64 ? -28 : -36,
          pitchDeg: -24,
          range: t < 0.64 ? 115 : 74,
          durationSec: 0.95,
        })
      }

      this.runtime.setProcessHighlight({
        suctionPipeActive: false,
        beltConveyorActive: false,
        elevatorActive: false,
        airSlideActive: false,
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
    } else if (step.id === 'steel-gantry-to-apron') {
      // Strictly matching CAD《钢筋钢材仓库与门式起重机联合吊装位置关系示意图》:
      // 0.00..0.24: Pure +Z HIGH LIFT straight to 19.4m (cargo bottom 17.9m, clearing 13.0m extended warehouse bridge-crane beam by +4.9m!)
      // 0.24..0.50: Pure +Y horizontal traverse at HIGH CLEARANCE (19.4m) cleanly OVER the 13.0m outdoor bridge-crane beam & outer columns to APRON_TARGET_Y (1668.25)
      // 0.50..0.72: Pure -Z SLOW vertical descent straight down into ±0.000 handover platform (19.4m -> 1.60m, cargoZ = 0.50m)
      // 0.72..0.76: Demagnetize & stable release pause on platform
      // 0.76..0.90: Pure +Z empty spreader MUST hoist all the way back UP to 19.4m before retracting (ZERO beam collision!)
      // 0.90..1.00: Pure -Y trolley retraction at 19.4m back over railway safe zone (trolleyOffset -> 0)
      const HIGH_CLEAR_Z = 19.4
      if (t < 0.24) {
        const p = easeInOut(t / 0.24)
        crPose = {
          gantryX: activeBay.cadX,
          gantryY: CR02.cadY,
          trolleyOffset: CR_TROLLEY_TRACK_OFFSET,
          hoistHeight: lerp(3.12, HIGH_CLEAR_Z, p),
          payloadTons: 28.5,
        }
        cargoPose = { cadX: crPose.gantryX, cadY: crPose.gantryY + crPose.trolleyOffset, headingDeg: 0 }
        cargoZ = Math.max(CARGO_ON_APRON_Z, crPose.hoistHeight - 1.1)
      } else if (t < 0.50) {
        const p = easeInOut((t - 0.24) / 0.26)
        crPose = {
          gantryX: activeBay.cadX,
          gantryY: CR02.cadY,
          trolleyOffset: lerp(CR_TROLLEY_TRACK_OFFSET, CR_TROLLEY_APRON_OFFSET, p),
          hoistHeight: HIGH_CLEAR_Z,
          payloadTons: 28.5,
        }
        cargoPose = { cadX: crPose.gantryX, cadY: crPose.gantryY + crPose.trolleyOffset, headingDeg: 0 }
        cargoZ = HIGH_CLEAR_Z - 1.1
      } else if (t < 0.72) {
        const p = easeInOut((t - 0.50) / 0.22)
        crPose = {
          gantryX: activeBay.cadX,
          gantryY: CR02.cadY,
          trolleyOffset: CR_TROLLEY_APRON_OFFSET,
          hoistHeight: lerp(HIGH_CLEAR_Z, 1.6, p),
          payloadTons: 28.5,
        }
        cargoPose = { cadX: activeBay.cadX, cadY: APRON_TARGET_Y, headingDeg: 0 }
        cargoZ = Math.max(CARGO_ON_APRON_Z, crPose.hoistHeight - 1.1)
      } else if (t < 0.76) {
        crPose = {
          gantryX: activeBay.cadX,
          gantryY: CR02.cadY,
          trolleyOffset: CR_TROLLEY_APRON_OFFSET,
          hoistHeight: 1.6,
          payloadTons: 0,
        }
        cargoPose = { cadX: activeBay.cadX, cadY: APRON_TARGET_Y, headingDeg: 0 }
        cargoZ = CARGO_ON_APRON_Z
      } else if (t < 0.90) {
        const p = easeInOut((t - 0.76) / 0.14)
        crPose = {
          gantryX: activeBay.cadX,
          gantryY: CR02.cadY,
          trolleyOffset: CR_TROLLEY_APRON_OFFSET,
          hoistHeight: lerp(1.6, HIGH_CLEAR_Z, p),
          payloadTons: 0,
        }
        cargoPose = { cadX: activeBay.cadX, cadY: APRON_TARGET_Y, headingDeg: 0 }
        cargoZ = CARGO_ON_APRON_Z
      } else {
        const p = easeInOut((t - 0.90) / 0.10)
        crPose = {
          gantryX: activeBay.cadX,
          gantryY: CR02.cadY,
          trolleyOffset: lerp(CR_TROLLEY_APRON_OFFSET, 0, p),
          hoistHeight: HIGH_CLEAR_Z,
          payloadTons: 0,
        }
        cargoPose = { cadX: activeBay.cadX, cadY: APRON_TARGET_Y, headingDeg: 0 }
        cargoZ = CARGO_ON_APRON_Z
      }

      // True SCS tandem safety interlock: BC-07 stays safely parked INSIDE the warehouse (Y=1694.0m, >25m clear!) until CR-02 clears completely!
      bcPose = {
        cadX: activeBay.cadX,
        bridgeY: 1694.0,
        trolleyOffsetX: 0,
        hoistHeight: 9.5,
        payloadTons: 0,
      }

      // Side-oblique CAD-section angle clearly revealing the 19.4m high-lift crossing OVER the 13.0m extended warehouse bridge-crane beam!
      if (!replayMode) {
        this.runtime.trackPoint?.(null)
        this.runtime.focusPoint?.({
          tag: 'steel-2-cad-highlift-section',
          cadX: activeBay.cadX,
          cadY: 1656.5,
          cadZ: 10.5,
          radius: 28,
          headingDeg: -56,
          pitchDeg: -15,
          range: 112,
          durationSec: 0.9,
        })
      }

      this.runtime.setProcessHighlight({
        suctionPipeActive: false,
        beltConveyorActive: false,
        elevatorActive: false,
        airSlideActive: false,
        spoutActive: false,
        antiCollisionActive: true,
        gapLabelPos: { cadX: activeBay.cadX + 12, cadY: APRON_TARGET_Y },
        gapDistanceM: gapDist,
        laserFromPos: { cadX: crPose.gantryX, cadY: crPose.gantryY + crPose.trolleyOffset, cadZ: crPose.hoistHeight },
        laserTargetPos: { cadX: bcPose.cadX, cadY: bcPose.bridgeY, cadZ: 13.0 },
        fenceActive: t >= 0.50,
        fencePos: { cadX: activeBay.cadX, cadY: APRON_TARGET_Y },
        fenceLabel:
          t < 0.24
            ? `${activeGantryId} 纯+Z 起吊至 19.4m 最高安全净空（避让 13m 仓库横梁）…`
            : t < 0.50
              ? `${activeGantryId} 保持 19.4m 高位纯+Y 安全越过 13m 仓库外伸桥吊横梁 ✓`
              : t < 0.72
                ? '对准 ±0.000 月台卸货区 · 纯-Z 缓缓垂直下放落稳…'
                : t < 0.90
                  ? '落稳脱磁 · 门吊空钩先纯+Z 升回 19.4m 最高净空…'
                  : '门吊高位安全退回铁路侧 · 联锁释放准备切室内桥吊 ✓',
        underSiloFenceActive: false,
        wbInText: '',
        wbOutText: '',
        bayWarningPos: null,
        bayWarningText: '',
        activeVehicleBadge: null,
      })
    } else if (step.id === 'steel-bridge-inbound') {
      // STRICTLY 1D LINEAR TRANSFER ALONG EXTENDED OUTDOOR PLATFORM RUNWAY BEAMS INTO BAY 07 DEDICATED EMPTY SLOT:
      // CR-02 smoothly glides west (no sudden teleport!) at 19.4m high clearance so view is 100% unobstructed.
      // 0.00..0.18: BC-07 pure -Y glides out along the newly built outdoor extended runway beams (Y: 1694.0 -> 1668.25)
      // 0.18..0.30: Pure -Z lower magnet onto steel bundle on ±0.000 platform (9.5 -> 1.50m)
      // 0.30..0.36: Magnetize hold & anti-sway lock confirmation
      // 0.36..0.48: Pure +Z lift steel smoothly to 6.4m (cargoZ = 5.4m clearing indoor stacks!)
      // 0.48..0.70: Pure +Y bridge travel North back into Bay 07 Row 4 (1668.25 -> 1709.5)
      // 0.70..0.82: Pure +X trolley traverse East over dedicated empty demo slot (0 -> +6.5m)
      // 0.82..0.93: Pure -Z lower steel FLUSH onto timber sleepers (cargoZ = 0.62m)
      // 0.93..1.00: Demagnetize & pure +Z retract magnet clear (1.62 -> 7.2m)
      const crClearP = easeInOut(Math.min(1, t / 0.14))
      crPose = {
        ...CR_HOME,
        gantryX: lerp(activeBay.cadX, activeBay.cadX - 24.0, crClearP),
        trolleyOffset: 0,
        hoistHeight: 19.4,
      }

      if (t < 0.18) {
        const p = easeInOut(t / 0.18)
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: lerp(1694.0, BC_APRON_Y, p),
          trolleyOffsetX: 0,
          hoistHeight: 9.5,
          grabOpen: 1,
          payloadTons: 0,
        }
        cargoPose = { cadX: activeBay.cadX, cadY: APRON_TARGET_Y, headingDeg: 0 }
        cargoZ = CARGO_ON_APRON_Z
      } else if (t < 0.30) {
        const p = easeInOut((t - 0.18) / 0.12)
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: BC_APRON_Y,
          trolleyOffsetX: 0,
          hoistHeight: lerp(9.5, grabApronHoistZ, p),
          grabOpen: 1,
          payloadTons: 0,
        }
        cargoPose = { cadX: activeBay.cadX, cadY: APRON_TARGET_Y, headingDeg: 0 }
        cargoZ = CARGO_ON_APRON_Z
      } else if (t < 0.36) {
        const clampP = easeInOut((t - 0.30) / 0.06)
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: BC_APRON_Y,
          trolleyOffsetX: 0,
          hoistHeight: grabApronHoistZ,
          grabOpen: lerp(1, 0, clampP),
          payloadTons: clampP >= 0.6 ? inboundPayload : 0,
        }
        cargoPose = { cadX: activeBay.cadX, cadY: APRON_TARGET_Y, headingDeg: 0 }
        cargoZ = CARGO_ON_APRON_Z
      } else if (t < 0.48) {
        const p = easeInOut((t - 0.36) / 0.12)
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: BC_APRON_Y,
          trolleyOffsetX: 0,
          hoistHeight: lerp(grabApronHoistZ, 6.08, p),
          grabOpen: 0,
          payloadTons: inboundPayload,
        }
        cargoPose = { cadX: activeBay.cadX, cadY: BC_APRON_Y, headingDeg: 0 }
        cargoZ = Math.max(CARGO_ON_APRON_Z, bcPose.hoistHeight - grabOffsetZ)
      } else if (t < 0.70) {
        const p = easeInOut((t - 0.48) / 0.22)
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: lerp(BC_APRON_Y, BC_STACK_Y, p),
          trolleyOffsetX: 0,
          hoistHeight: 6.08,
          grabOpen: 0,
          payloadTons: inboundPayload,
        }
        cargoPose = { cadX: activeBay.cadX, cadY: bcPose.bridgeY, headingDeg: 0 }
        cargoZ = 6.08 - grabOffsetZ
      } else if (t < 0.82) {
        const p = easeInOut((t - 0.70) / 0.12)
        const offX = lerp(0, STACK_OFFSET_X, p)
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: BC_STACK_Y,
          trolleyOffsetX: offX,
          hoistHeight: 6.08,
          grabOpen: 0,
          payloadTons: inboundPayload,
        }
        cargoPose = { cadX: activeBay.cadX + offX, cadY: BC_STACK_Y, headingDeg: 0 }
        cargoZ = 6.08 - grabOffsetZ
      } else if (t < 0.91) {
        const p = easeInOut((t - 0.82) / 0.09)
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: BC_STACK_Y,
          trolleyOffsetX: STACK_OFFSET_X,
          hoistHeight: lerp(6.08, grabSlotHoistZ, p),
          grabOpen: 0,
          payloadTons: inboundPayload,
        }
        cargoPose = { cadX: stackCadX, cadY: BC_STACK_Y, headingDeg: 0 }
        cargoZ = Math.max(CARGO_ON_SLOT_Z, bcPose.hoistHeight - grabOffsetZ)
      } else if (t < 0.95) {
        const openP = easeInOut((t - 0.91) / 0.04)
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: BC_STACK_Y,
          trolleyOffsetX: STACK_OFFSET_X,
          hoistHeight: grabSlotHoistZ,
          grabOpen: lerp(0, 1, openP),
          payloadTons: 0,
        }
        cargoPose = { cadX: stackCadX, cadY: BC_STACK_Y, headingDeg: 0 }
        cargoZ = CARGO_ON_SLOT_Z
      } else {
        const p = easeInOut((t - 0.95) / 0.05)
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: BC_STACK_Y,
          trolleyOffsetX: STACK_OFFSET_X,
          hoistHeight: lerp(grabSlotHoistZ, 7.2, p),
          grabOpen: 1,
          payloadTons: 0,
        }
        cargoPose = { cadX: stackCadX, cadY: BC_STACK_Y, headingDeg: 0 }
        cargoZ = CARGO_ON_SLOT_Z
      }

      // First clearly frame BC-07 gliding out on the outdoor extended platform runway beams, then smoothly track inside Bay 07!
      if (!replayMode) {
        const inBayCam = t >= 0.45
        this.runtime.trackPoint?.({
          tag: 'steel-3-bridge-closeup',
          cadX: activeBay.cadX + bcPose.trolleyOffsetX,
          cadY: bcPose.bridgeY,
          cadZ: inBayCam ? Math.max(2.6, bcPose.hoistHeight * 0.65) : 5.5,
          headingDeg: inBayCam ? -26 : -44,
          pitchDeg: inBayCam ? -28 : -22,
          range: inBayCam ? 34 : 52,
          smoothing: 0.18,
        })
      }

      this.runtime.setProcessHighlight({
        suctionPipeActive: false,
        beltConveyorActive: false,
        elevatorActive: false,
        airSlideActive: false,
        spoutActive: false,
        antiCollisionActive: false,
        laserFromPos: null,
        laserTargetPos: null,
        fenceActive: true,
        fencePos: { cadX: activeBay.cadX + bcPose.trolleyOffsetX, cadY: bcPose.bridgeY },
        fenceLabel:
          t < 0.18
            ? `${activeBcId} 张开液压抱爪沿月台外伸梁平稳驶出…`
            : t < 0.30
              ? `${activeBcId} 纯-Z 下放液压抱爪包络月台钢材捆…`
              : t < 0.36
                ? `${activeBcId} 前后六组液压抱爪同步合拢抱紧 (${inboundPayload}t) ✓`
                : t < 0.82
                  ? `${activeBcId} 抱爪锁紧起升越垛入库 → 对准 ${bayNumStr} 跨空位`
                  : `${activeBcId} 精准落稳枕木 · 液压抱爪张开释放 ✓`,
        underSiloFenceActive: false,
        wbInText: '',
        wbOutText: '',
        bayWarningPos: null,
        bayWarningText: '',
        activeVehicleBadge: null,
      })
    } else if (step.id === 'steel-truck-enter-wide') {
      // YELLOW STEEL ONE-WAY LOOP ENTRY:
      // East Gate North lane (keep-right!) -> WB-TRUCK-02 -> Main Trunk North lane (Y=1619.5) West -> NE ramp
      // -> Rebar North Outer Road (Y=1747.0) West -> NW U-turn (X≈3498) -> Rebar West Portal driving EAST (Y=1725.0) -> Bay 07/03!
      crPose = { ...CR_HOME, gantryX: activeBay.cadX }
      bcPose = {
        cadX: activeBay.cadX,
        bridgeY: BC_STACK_Y,
        trolleyOffsetX: STACK_OFFSET_X,
        hoistHeight: 6.8,
        grabOpen: 1,
        payloadTons: 0,
      }
      cargoPose = { cadX: stackCadX, cadY: BC_STACK_Y, headingDeg: 0 }
      cargoZ = CARGO_ON_SLOT_Z

      if (t < 0.12) {
        truckPose = followPolyline(
          [
            [4612.0, 1631.8],
            [4588.0, 1630.5],
            WB_IN_EAST_PT,
            [WB_IN.cadX, WB_IN.cadY],
          ],
          easeInOut(t / 0.12),
          WB_IN_HEADING,
        )
      } else if (t < 0.24) {
        truckPose = { cadX: WB_IN.cadX, cadY: WB_IN.cadY, headingDeg: WB_IN_HEADING }
      } else if (t < 0.46) {
        truckPose = followPolyline(
          [
            [WB_IN.cadX, WB_IN.cadY],
            WB_IN_WEST_PT,
            [4520.0, 1619.5],
            [4120.0, 1619.5],
            [4088.8, 1668.5],
            [3998.5, 1732.0],
            [3966.0, 1747.0],
          ],
          easeInOut((t - 0.24) / 0.22),
          180,
        )
      } else if (t < 0.72) {
        truckPose = followPolyline(
          [
            [3966.0, 1747.0],
            [3519.8, 1747.05],
          ],
          easeInOut((t - 0.46) / 0.26),
          180,
        )
      } else if (t < 0.84) {
        // Exact CAD NW Diagonal Road (CL[12] -> CL[05]) into Rebar Warehouse West Portal!
        truckPose = followPolyline(
          [
            [3519.8, 1747.05],
            [3481.5, 1726.8],
            [3479.8, 1725.04],
            [3555.0, 1725.04],
          ],
          easeInOut((t - 0.72) / 0.12),
          0,
        )
      } else if (t < 0.96) {
        truckPose = followPolyline(
          [
            [3555.0, 1725.04],
            [truckParkX, TRUCK_LOAD_Y],
          ],
          easeInOut((t - 0.84) / 0.12),
          0,
        )
      } else {
        truckPose = truckDockedPose
      }

      const truckElev = computeFlatbedElevation(truckPose.cadX, truckPose.cadY)
      let followHeading = -22
      let followPitch = -44
      let followRange = 250
      if (t < 0.84) {
        followHeading = -22
        followPitch = -45
        followRange = t < 0.24 ? 235 : 260
      } else if (t < 0.92) {
        const p = easeInOut((t - 0.84) / 0.08)
        followHeading = lerp(-22, -16, p)
        followPitch = lerp(-45, -48, p)
        followRange = lerp(260, 175, p)
      } else {
        const p = easeInOut((t - 0.92) / 0.08)
        followHeading = lerp(-16, 22, p)
        followPitch = lerp(-48, -22, p)
        followRange = lerp(175, 32, p)
      }

      if (!replayMode) {
        this.runtime.trackPoint?.({
          tag: 'steel-truck-cinematic-follow',
          cadX: truckPose.cadX,
          cadY: truckPose.cadY,
          cadZ: truckElev + 2.4,
          headingDeg: followHeading,
          pitchDeg: followPitch,
          range: followRange,
          smoothing: 0.22,
        })
      }

      const enterBadge =
        t < 0.12
          ? '重型平板车 B项·63052 · 靠右驶上入口初磅'
          : t < 0.24
            ? '重型平板车 B项·63052 · WB-TRUCK-02 初磅停稳 (16.4t)'
            : t < 0.46
              ? '重型平板车 B项·63052 · 黄色流线：主干道北幅→东北斜道'
              : t < 0.72
                ? '重型平板车 B项·63052 · 沿钢筋库北侧外环路西行'
                : t < 0.84
                  ? '重型平板车 B项·63052 · 西北角掉头由西门驶入钢筋库'
                  : t < 0.96
                    ? '重型平板车 B项·63052 · 库内向东穿行对位装车位'
                    : '重型平板车 B项·63052 · 装车位停稳 ✓'

      this.runtime.setProcessHighlight({
        suctionPipeActive: false,
        beltConveyorActive: false,
        elevatorActive: false,
        airSlideActive: false,
        spoutActive: false,
        antiCollisionActive: false,
        laserFromPos: null,
        laserTargetPos: null,
        fenceActive: t >= 0.90,
        fencePos: { cadX: stackCadX, cadY: TRUCK_LOAD_Y },
        fenceLabel: t >= 0.96 ? '装车电子围栏闭锁 · 司机离车确认 · 准备桥吊装车 ✓' : '平板车由西门入库向东对位装车位…',
        underSiloFenceActive: false,
        wbInText:
          t <= 0.28
            ? t < 0.12
              ? 'WB-TRUCK-02 货车靠右缓速上磅中…'
              : t < 0.21
                ? 'WB-TRUCK-02 停稳初磅计量中（皮重采集）…'
                : 'WB-TRUCK-02 初磅完成 · 空车皮重 16.4 t ✓'
            : '',
        wbOutText: '',
        bayWarningPos: null,
        bayWarningText: '',
        activeVehicleBadge: { cadX: truckPose.cadX, cadY: truckPose.cadY, cadZ: truckElev, text: enterBadge },
      })
    } else {
      // STEP 5 ('steel-load-and-exit-wide'):
      // PART A (0.00..0.40): Precision BC-07/BC-03 loading onto EASTBOUND flatbed truck (center at stackCadX, 1725.0)
      // PART B (0.40..1.00): Exit Rebar EAST Portal -> SE diagonal ramp -> Main Trunk South lane East -> South of Mech Warehouse -> WB-TRUCK-01 (+59°) -> East Gate South lane!
      crPose = { ...CR_HOME, gantryX: activeBay.cadX }

      if (t < 0.06) {
        const p = easeInOut(t / 0.06)
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: BC_STACK_Y,
          trolleyOffsetX: STACK_OFFSET_X,
          hoistHeight: lerp(6.8, grabSlotHoistZ, p),
          grabOpen: 1,
          payloadTons: 0,
        }
        truckPose = truckDockedPose
        cargoPose = { cadX: stackCadX, cadY: BC_STACK_Y, headingDeg: 0 }
        cargoZ = CARGO_ON_SLOT_Z
      } else if (t < 0.10) {
        const clampP = easeInOut((t - 0.06) / 0.04)
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: BC_STACK_Y,
          trolleyOffsetX: STACK_OFFSET_X,
          hoistHeight: grabSlotHoistZ,
          grabOpen: lerp(1, 0, clampP),
          payloadTons: clampP >= 0.5 ? activePayload : 0,
        }
        truckPose = truckDockedPose
        cargoPose = { cadX: stackCadX, cadY: BC_STACK_Y, headingDeg: 0 }
        cargoZ = CARGO_ON_SLOT_Z
      } else if (t < 0.16) {
        const p = easeInOut((t - 0.10) / 0.06)
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: BC_STACK_Y,
          trolleyOffsetX: STACK_OFFSET_X,
          hoistHeight: lerp(grabSlotHoistZ, 4.48, p),
          grabOpen: 0,
          payloadTons: activePayload,
        }
        truckPose = truckDockedPose
        cargoPose = { cadX: stackCadX, cadY: BC_STACK_Y, headingDeg: 0 }
        cargoZ = Math.max(CARGO_ON_SLOT_Z, bcPose.hoistHeight - grabOffsetZ)
      } else if (t < 0.26) {
        const p = easeInOut((t - 0.16) / 0.10)
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: lerp(BC_STACK_Y, TRUCK_LOAD_Y, p),
          trolleyOffsetX: STACK_OFFSET_X,
          hoistHeight: 4.48,
          grabOpen: 0,
          payloadTons: activePayload,
        }
        truckPose = truckDockedPose
        cargoPose = { cadX: stackCadX, cadY: bcPose.bridgeY, headingDeg: 0 }
        cargoZ = 4.48 - grabOffsetZ
      } else if (t < 0.33) {
        const p = easeInOut((t - 0.26) / 0.07)
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: TRUCK_LOAD_Y,
          trolleyOffsetX: STACK_OFFSET_X,
          hoistHeight: lerp(4.48, grabTruckHoistZ, p),
          grabOpen: 0,
          payloadTons: activePayload,
        }
        truckPose = truckDockedPose
        cargoPose = { cadX: stackCadX, cadY: TRUCK_LOAD_Y, headingDeg: 0 }
        cargoZ = Math.max(2.08, bcPose.hoistHeight - grabOffsetZ)
      } else if (t < 0.36) {
        const openP = easeInOut((t - 0.33) / 0.03)
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: TRUCK_LOAD_Y,
          trolleyOffsetX: STACK_OFFSET_X,
          hoistHeight: grabTruckHoistZ,
          grabOpen: lerp(0, 1, openP),
          payloadTons: 0,
        }
        truckPose = truckDockedPose
        cargoPose = { cadX: stackCadX, cadY: TRUCK_LOAD_Y, headingDeg: 0 }
        cargoZ = 2.08
      } else if (t < 0.40) {
        const p = easeInOut((t - 0.36) / 0.04)
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: TRUCK_LOAD_Y,
          trolleyOffsetX: STACK_OFFSET_X,
          hoistHeight: lerp(grabTruckHoistZ, 8.8, p),
          grabOpen: 1,
          payloadTons: 0,
        }
        truckPose = truckDockedPose
        cargoPose = { cadX: stackCadX, cadY: TRUCK_LOAD_Y, headingDeg: 0 }
        cargoZ = 2.08
      } else {
        const retP = easeInOut(Math.min(1, (t - 0.40) / 0.12))
        bcPose = {
          cadX: activeBay.cadX,
          bridgeY: lerp(TRUCK_LOAD_Y, activeBay.bridgeParkY, retP),
          trolleyOffsetX: lerp(STACK_OFFSET_X, 0, retP),
          hoistHeight: lerp(8.8, 9.5, retP),
          grabOpen: lerp(1, 0, retP),
          payloadTons: 0,
        }
        if (t < 0.54) {
          // Straight EAST out Rebar Warehouse East Portal -> down SE diagonal ramp onto Main Trunk South lane (Y=1613.5)!
          truckPose = followPolyline(
            [
              [truckParkX, TRUCK_LOAD_Y],
              [3947.61, 1725.04],
              [3998.51, 1725.04],
              [4075.92, 1676.85],
              [4088.81, 1666.62],
              [4120.0, 1613.5],
            ],
            easeInOut((t - 0.40) / 0.14),
            0,
          )
        } else if (t < 0.68) {
          // Main Trunk South outbound lane East to Parking West road (X=4324.11)
          truckPose = followPolyline(
            [
              [4120.0, 1613.5],
              [4324.11, 1613.5],
            ],
            easeInOut((t - 0.54) / 0.14),
            0,
          )
        } else if (t < 0.86) {
          // Shared Exit Detour South of Electromechanical Warehouse (Y=1496.8) -> SE diagonal onto WB-TRUCK-01!
          truckPose = followPolyline(
            [
              [4324.11, 1613.5],
              [4324.11, 1496.8],
              [4496.0, 1496.8],
              [4524.24, 1551.8],
              WB_OUT_SW_PT,
              [WB_OUT.cadX, WB_OUT.cadY],
            ],
            easeInOut((t - 0.68) / 0.18),
            WB_OUT_HEADING,
          )
        } else if (t < 0.94) {
          truckPose = { cadX: WB_OUT.cadX, cadY: WB_OUT.cadY, headingDeg: WB_OUT_HEADING }
        } else {
          truckPose = followPolyline(
            [
              [WB_OUT.cadX, WB_OUT.cadY],
              WB_OUT_NE_PT,
              [4566.0, 1623.5],
              [4588.0, 1626.8],
              [4614.0, 1627.4],
            ],
            easeInOut((t - 0.94) / 0.06),
            0,
          )
        }
        const truckRad = (truckPose.headingDeg * Math.PI) / 180
        cargoPose = {
          cadX: truckPose.cadX - 1.9 * Math.cos(truckRad),
          cadY: truckPose.cadY + 1.9 * Math.sin(truckRad),
          headingDeg: truckPose.headingDeg,
        }
        cargoZ = computeFlatbedElevation(truckPose.cadX, truckPose.cadY) + 2.02
      }

      const truckElev = computeFlatbedElevation(truckPose.cadX, truckPose.cadY)
      if (!replayMode) {
        if (t < 0.40) {
          this.runtime.trackPoint?.({
            tag: 'steel-truck-cinematic-follow',
            cadX: stackCadX - 1.2,
            cadY: lerp(BC_STACK_Y + 3, TRUCK_LOAD_Y - 1, clamp01((t - 0.10) / 0.22)),
            cadZ: 3.0,
            headingDeg: 22,
            pitchDeg: -22,
            range: 28,
            smoothing: 0.2,
          })
        } else {
          let exitHeading = -132
          let exitPitch = -44
          let exitRange = 245
          if (t < 0.48) {
            const p = easeInOut((t - 0.40) / 0.08)
            exitHeading = lerp(22, -24, p)
            exitPitch = lerp(-22, -46, p)
            exitRange = lerp(28, 250, p)
          } else if (t < 0.68) {
            exitHeading = -24
            exitPitch = -45
            exitRange = 250
          } else {
            exitHeading = -132
            exitPitch = -43
            exitRange = 238
          }
          this.runtime.trackPoint?.({
            tag: 'steel-truck-cinematic-follow',
            cadX: truckPose.cadX,
            cadY: truckPose.cadY,
            cadZ: truckElev + 2.4,
            headingDeg: exitHeading,
            pitchDeg: exitPitch,
            range: exitRange,
            smoothing: 0.18,
          })
        }
      }

      const exitBadge =
        t < 0.40
          ? null
          : {
              cadX: truckPose.cadX,
              cadY: truckPose.cadY,
              cadZ: truckElev,
              text:
                t < 0.54
                  ? '重型平板车 B项·63052 · 满载直出钢筋库东门'
                  : t < 0.68
                    ? '重型平板车 B项·63052 · 主干道南幅靠右东行'
                    : t < 0.86
                      ? '重型平板车 B项·63052 · 南绕机电仓库前往出口复磅'
                      : t < 0.94
                        ? '重型平板车 B项·63052 · WB-TRUCK-01 复磅停稳 (38.4t)'
                        : '重型平板车 B项·63052 · 东大门南幅靠右离场 ✓',
            }

      this.runtime.setProcessHighlight({
        suctionPipeActive: false,
        beltConveyorActive: false,
        elevatorActive: false,
        airSlideActive: false,
        spoutActive: false,
        antiCollisionActive: t < 0.36,
        gapLabelPos: { cadX: stackCadX + 6, cadY: TRUCK_LOAD_Y },
        gapDistanceM: gapDist,
        laserFromPos: { cadX: bcPose.cadX + bcPose.trolleyOffsetX, cadY: bcPose.bridgeY, cadZ: bcPose.hoistHeight },
        laserTargetPos: { cadX: stackCadX, cadY: TRUCK_LOAD_Y, cadZ: 2.8 },
        fenceActive: t < 0.40,
        fencePos: { cadX: stackCadX, cadY: TRUCK_LOAD_Y },
        fenceLabel:
          t < 0.10
            ? `${activeBcId} 张开液压抱爪下放 → 六爪合拢抱紧 (${activePayload}t)…`
            : t < 0.26
              ? `${activeBcId} 液压抱爪锁紧平移对准东向平板车鞍座`
              : t < 0.36
                ? `${activeBcId} 慢速落位汽车鞍座 · 液压抱爪张开释放…`
                : '抱爪升离退让 · 平板车顺向直出东门离场 ✓',
        underSiloFenceActive: false,
        wbInText: '',
        wbOutText:
          t >= 0.82
            ? t < 0.86
              ? 'WB-TRUCK-01 满载货车缓速上磅中…'
              : t < 0.92
                ? 'WB-TRUCK-01 停稳复磅计量中（毛重核验）…'
                : 'WB-TRUCK-01 复磅完成 · 38.4 t（净重 22.0 t ✓）'
            : '',
        bayWarningPos: t >= 0.90 ? { cadX: activeBay.cadX, cadY: activeBay.cadY } : null,
        bayWarningText: t >= 0.90 ? `${bayNumStr}跨 高库存预警 82.5% (16,500t)` : '',
        activeVehicleBadge: exitBadge,
      })
    }

    this.positionSteelGantriesSafely(activeGantryId, crPose)
    this.runtime.setBridgeCranePose(activeBcId, bcPose)
    this.syncThreeCarSteelTrain(trainCenterX)
    this.runtime.setVehiclePose('TRUCK-FLAT-01', truckPose, computeFlatbedElevation(truckPose.cadX, truckPose.cadY))
    this.runtime.setVehiclePose('TRUCK-TANK-01', TANKER_STANDBY_STAGING, 0.0)
    this.syncActiveSteelCargo(cargoPose, cargoZ)

    this.runtime.requestRender()
  }

  private emitState(localProgress: number) {
    const step = STEEL_UNLOAD_STEPS[this.stepIndex]
    const total = STEEL_UNLOAD_STEPS.length
    const progress = this.completed
      ? 100
      : Math.round(((this.stepIndex + localProgress) / total) * 100)
    const activePayload = this.subMode === 'coil_chook' ? 31.2 : 22.0
    const payloadTons =
      step.id === 'steel-arrival'
        ? localProgress >= 0.88
          ? 28.5
          : 0
        : step.id === 'steel-gantry-to-apron'
          ? localProgress < 0.72
            ? 28.5
            : 0
          : step.id === 'steel-bridge-inbound'
            ? localProgress >= 0.30 && localProgress <= 0.93
              ? this.subMode === 'coil_chook'
                ? 29.6
                : 19.2
              : 0
            : step.id === 'steel-load-and-exit-wide' && localProgress >= 0.08 && localProgress <= 0.34
              ? activePayload
              : 0

    this.onChange({
      processKind: 'steel',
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
