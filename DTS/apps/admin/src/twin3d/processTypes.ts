import type { AlertItem } from '@/stores/alert'
import type { EquipmentDef } from './constants'
import type { CameraFocusTarget, CameraPresetId, CameraTrackTarget } from './cameraPresets'
import type { OperationStatus } from './phase6'
import type { VehiclePose } from './vehicleAnimator'
import type { BridgeCranePose, CranePose, SiloLoaderPose, TipperPose } from './models/buildEquipment'

export type ProcessKind = 'steel' | 'bulk'

export interface InterlockChecklistItem {
  label: string
  passed: boolean
}

export interface ProcessHighlightState {
  suctionPipeActive: boolean
  dustReturnActive?: boolean
  beltConveyorActive: boolean
  elevatorActive: boolean
  airSlideActive: boolean
  activeSiloId?: string | null
  spoutActive: boolean
  spoutX: number
  spoutY: number
  antiCollisionActive: boolean
  gapLabelPos: { cadX: number; cadY: number }
  gapDistanceM: number
  laserFromPos: { cadX: number; cadY: number; cadZ?: number } | null
  laserTargetPos: { cadX: number; cadY: number; cadZ?: number } | null
  fenceActive: boolean
  fencePos: { cadX: number; cadY: number }
  fenceLabel: string
  underSiloFenceActive: boolean
  underSiloFencePos: { cadX: number; cadY: number }
  underSiloFenceText: string
  wbInText: string
  wbOutText: string
  bayWarningPos: { cadX: number; cadY: number } | null
  bayWarningText: string
  activeVehicleBadge: { cadX: number; cadY: number; cadZ?: number; text: string } | null
}

export interface ProcessDemoState {
  processKind: ProcessKind
  running: boolean
  completed: boolean
  stepIndex: number
  /** Slide 40 顶部 5 步工序栏当前高亮序号 (0..4) */
  phaseIndex: number
  stepCount: number
  title: string
  narration: string
  progress: number
  /** 当前核心设备实时负载或定量装车重量（吨） */
  payloadTons: number
  /** 当前 SCS 防碰撞实时测距（米） */
  safetyDistanceM: number
  /** 当前安全联锁回执清单（门吊/翻箱/库底接地/电子围栏） */
  interlockChecks: InterlockChecklistItem[]
}

export interface UnifiedProcessRuntime {
  setCamera: (id: CameraPresetId) => void
  focusPoint?: (target: CameraFocusTarget) => void
  trackPoint?: (target: CameraTrackTarget | null) => void
  resetUserCameraHold?: () => void
  setDeviceStatus: (id: string, status: EquipmentDef['status']) => void
  setEquipmentLabel: (id: string, text: string) => void
  setStockyardQuantity: (cargoId: string, quantity: number) => void
  setSiloInventory?: (siloId: string, tons: number) => void
  setOperationState: (taskId: string, progress: number, status: OperationStatus) => void
  setVehiclePose: (id: string, pose: VehiclePose, height?: number, pitchDeg?: number, rollDeg?: number) => void
  setActorVisible: (id: string, visible: boolean) => void
  setCranePose: (id: string, pose: CranePose) => void
  setBridgeCranePose: (id: string, pose: BridgeCranePose) => void
  setTipperPose: (id: string, pose: TipperPose) => void
  setLoaderPose: (id: string, pose: SiloLoaderPose) => void
  setProcessHighlight: (patch: Partial<ProcessHighlightState>) => void
  addAlert: (alert: Omit<AlertItem, 'time' | 'handled'>) => void
  clearAlerts: () => void
  requestRender: () => void
}

export interface ReplayActorsContext {
  /** 钢材线门吊 CR-01 | CR-02 | CR-03（默认 CR-02） */
  gantryId: 'CR-01' | 'CR-02' | 'CR-03'
  /** 散料线门吊 CR-BULK-01 | CR-BULK-02 | CR-BULK-03（默认 CR-BULK-02） */
  bulkGantryId: 'CR-BULK-01' | 'CR-BULK-02' | 'CR-BULK-03'
  /** 钢筋库室内桥吊 BC-01..BC-13（默认 BC-07） */
  bridgeId: string
  /** 钢筋库跨位序号 1..13（默认 7） */
  bayIndex: number
  /** 移动翻箱机 TIPPER-01..TIPPER-08（默认 TIPPER-02） */
  tipperId: string
  /** 散料筒仓 SILO-01..SILO-40（默认 SILO-09） */
  siloId: string
  /** 关联斗提机 ELV-01..ELV-04（默认 ELV-02） */
  elevatorId: string
  /** 关联散装机 LOADER-01..LOADER-04（默认 LOADER-02） */
  loaderId: string
  /** 日志中是否解析到实际设备/库位（false 表示走默认兜底） */
  detectedFromLog: boolean
  /** 从日志中提取到的规范化设备/库位编码清单 */
  detectedDeviceCodes: string[]
}

export interface ProcessControllerHandle {
  readonly kind: ProcessKind
  start: () => void
  pause: () => void
  reset: () => void
  jumpToStep: (stepIndex: number, autoPlay?: boolean) => void
  renderAt?: (
    stepIndex: number,
    fraction: number,
    options?: { replayMode?: boolean; replayActors?: ReplayActorsContext },
  ) => void
  prevStep: (autoPlay?: boolean) => void
  nextStep: (autoPlay?: boolean) => void
  setSingleStep: (enabled: boolean) => void
  destroy: () => void
}

export function lerp(a: number, b: number, t: number): number {
  return a + (b - a) * t
}

export function lerpVehicle(from: VehiclePose, to: VehiclePose, t: number): VehiclePose {
  const dx = to.cadX - from.cadX
  const dy = to.cadY - from.cadY
  const dist = Math.hypot(dx, dy)
  const travelHeadingDeg = dist > 0.2 ? (Math.atan2(-dy, dx) * 180) / Math.PI : lerp(from.headingDeg, to.headingDeg, t)
  return {
    cadX: lerp(from.cadX, to.cadX, t),
    cadY: lerp(from.cadY, to.cadY, t),
    headingDeg: travelHeadingDeg,
  }
}

export const STEEL_FIVE_PHASES = [
  '1. 东风4D+7车专列进线/门吊对位',
  '2. 门吊高位越梁/月台卸货区落稳',
  '3. 室内桥吊外伸接驳/落入专用空位',
  '4. 黄色流线靠右过磅/西门入库对位',
  '5. 桥吊装车/东门出库南绕机电库复磅',
] as const

export const BULK_FIVE_PHASES = [
  '1. 东风4D+8车16箱进线/门吊落箱',
  '2. 重载翻箱机入棚/拔销自动开箱门',
  '3. 75°顺轨前倾卸料→通廊→7°斜槽入仓',
  '4. 回落0°关门/东退露天位/吊回平车',
  '5. 蓝色流线西外环绕行/横向倒车入仓',
  '6. 仓底接灰(32t)/北出南绕机电库复磅',
] as const

export const BULK_SIX_PHASES = BULK_FIVE_PHASES
