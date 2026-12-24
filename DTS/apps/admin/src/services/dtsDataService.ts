/**
 * S5 双模式数据服务（严格遵守“只监不控”只读边界）：
 * - 模式 1（realtime_readonly）：优先只读轮询 S1~S4 数据库网关 REST API（/api/v1/dts/*）与原生 WS；
 *   若内网/离线不可达则自动降级到本地推演并显式标注数据质量码。
 * - 模式 2（offline_sim）：本地离线演示模式，按 CAD 图纸与两份 .eddx 工艺逻辑确定性推演。
 *
 * 全面对齐组长《系统需求功能工作簿 v3.1》与 2026-11-22 需求规格书（SRS）：
 * - R-D01 ~ R-D05 业务需求 ↔ F-D01/02/03/05/06/07/08/09 系统功能多对多双向挂载（F-D04 已停用留空）
 * - R-D03 显式拆分为 F-D06（固定工艺演示播放 SIM）与 F-D07（S1 真实任务节点接入与展示 X04）
 * - F-D09（S2 仓储库位账面库存 X08 与控制侧物理料位 X09 来源分拆映射，含 68 座二期预留空点位）
 */
import type { AlertItem, useAlertStore } from '@/stores/alert'
import { buildDefaultDeviceSnapshot, type DeviceStatusCode, type DeviceTelemetry, type useDeviceStore } from '@/stores/device'
import { API_BASE_URL, WS_URL } from '@/config/runtime'
import { MOCK_EQUIPMENT } from '@/twin3d/mock/mockData'
import { buildPsmsExceptionJumpUrl, buildPsmsRecordJumpUrl } from './psmsProcessClient'
import { buildSsoStartUrl } from './ssoJumpUrl'
import { restClient } from './restClient'
import { wsClient } from './wsClient'
import { resolveDefaultDataMode } from './dataSourceMode'
import {
  buildDefaultSafetySnapshotV6,
  buildDefaultStorageSnapshotV6,
  getSiloCodeForIndex,
  is32tChookBay,
  normalizeSafetySnapshotV6,
  normalizeStorageListV6,
  type DataProvenance,
  type SafetyTwinSnapshotV6,
  type StorageLocationStateV6,
} from './twinIntegrationContracts'

export type DataSourceMode = 'offline_sim' | 'realtime_readonly'
export type ProcessTrackMode = 'f_d06_sim' | 'f_d07_live'
export type DataQualityTag = 'GOOD' | 'SIM' | 'FALLBACK' | 'OFFLINE'
export type RegionCode = 'SHEN_TIE' | 'XIZANG_TIE' | 'WUHAN_TIE'

export const REGION_OPTIONS: Array<{ id: RegionCode; label: string; station: string }> = [
  { id: 'SHEN_TIE', label: 'B项目一区（联调基线）', station: 'B项目示范联调场站' },
  { id: 'XIZANG_TIE', label: 'B项目二区（隔离演示）', station: 'B项目二号货运站' },
  { id: 'WUHAN_TIE', label: 'B项目三区（隔离演示）', station: 'B项目三号中转站' },
]

// 默认固定为只读真实数据（即使构建时漏传 VITE_DEFAULT_DATA_MODE 也不会退回离线仿真）
export const DEFAULT_DATA_MODE: DataSourceMode = resolveDefaultDataMode(import.meta.env.VITE_DEFAULT_DATA_MODE)

export interface LiveTaskNodeItem {
  taskId: string
  planNo: string
  cargoName: string
  tonnage: number
  processChain: 'BULK_CEMENT_FLYASH' | 'STEEL_REBAR_20T' | 'STEEL_COIL_32T'
  processKind: 'bulk' | 'steel'
  steelSubMode: 'rebar_magnet' | 'coil_chook'
  currentStepIndex: number // 1-based (1..totalSteps) 对齐 SRS X-DT-01
  stepIndex0?: number // 0-based 兼容旧演示步号
  totalSteps?: number
  stepSource?: 'LIVE_S1_FIELD' | 'DERIVED_FROM_PLAN_STATUS' | 'FALLBACK_SIM'
  stepStatus: 'PENDING' | 'RUNNING' | 'HANDOVER_WAIT' | 'COMPLETED' | 'EXCEPTION'
  handoverWaitReason: string
  assignedDevices: string[]
  focusDeviceId: string
  sourceSystem: string
  qualityCode: 'GOOD' | 'UNCERTAIN' | 'FALLBACK' | 'SIM'
  contractNote: string
  updatedAt: string
}

export interface StorageLocationSummary extends StorageLocationStateV6 {}

export interface RequirementFunctionItem {
  fnId: 'F-D01' | 'F-D02' | 'F-D03' | 'F-D05' | 'F-D06' | 'F-D07' | 'F-D08' | 'F-D09'
  fnName: string
  reqIds: string
  collabCode: string
  partnerSystem: string
  roleInReq: string
  reuseRelation: string
  statusLabel: string
  actionLabel: string
}

export const REQUIREMENT_FUNCTION_MATRIX: RequirementFunctionItem[] = [
  {
    fnId: 'F-D01',
    fnName: '装卸区域场景与图层展示',
    reqIds: 'R-D01',
    collabCode: '本系统核心',
    partnerSystem: '《B项目场站平面图.dwg》局部米制平面底图',
    roleInReq: '展示散料区(40座四色分组筒仓/8台75°前倾翻箱机/地下42m³料斗/7°斜槽)与钢材区(13跨钢筋库/门吊/桥吊)，二期68仓默认留白可开关',
    reuseRelation: '支撑 R-D01 装卸工艺区场景可视化',
    statusLabel: '已上线 (V6.2)',
    actionLabel: '全景复位核验',
  },
  {
    fnId: 'F-D02',
    fnName: 'CAD与设备模型落位校核',
    reqIds: 'R-D01',
    collabCode: '本系统核心',
    partnerSystem: '《B项目场站平面图.dwg》+ 两份 11.14 .eddx',
    roleInReq: '在局部米制 CAD 平面内实算三维设备与40座筒仓落位残差，并单列待确认台账项',
    reuseRelation: '支撑 R-D01 图纸一致性核验（/dts/calibration）',
    statusLabel: '已上线 (实算残差)',
    actionLabel: '打开CAD校核页',
  },
  {
    fnId: 'F-D03',
    fnName: '设备对象映射与状态面板',
    reqIds: 'R-D02 / R-D04 / R-E08',
    collabCode: '协作 X03 / X09 / X10',
    partnerSystem: 'S3 EHMS 子系统 + 厂家控制系统',
    roleInReq: '拾取核心装卸设备展示实时状态、S3 EHMS 健康态势环/风险摘要与厂家 PLC 只读镜像信号',
    reuseRelation: '跨系统共享功能；同时支撑 R-D02、R-D04、R-E08',
    statusLabel: '已上线 (双端健康环)',
    actionLabel: '拾取CR-02核验',
  },
  {
    fnId: 'F-D09',
    fnName: '仓储库位账面库存与物理料位来源映射',
    reqIds: 'R-D01 / R-D02 / R-W01/05/06',
    collabCode: '协作 X08 / X09',
    partnerSystem: 'S2 装卸区仓储 WMS + 散料控制侧',
    roleInReq: '分来源展示53处一期库位(40仓+13跨)的S2账面吨数与X09物理料位(缺失置空不冒充)，预留68座二期空点位',
    reuseRelation: '跨系统共享功能；对齐 11-22 SRS F-D09 正式编号（F-D04已停用留空）',
    statusLabel: '已上线 (53+68预留)',
    actionLabel: '聚焦SILO-01核验',
  },
  {
    fnId: 'F-D05',
    fnName: '异常定位与跨系统信息联查',
    reqIds: 'R-D04 / R-E08 / R-S06',
    collabCode: '协作 X03 / X04 / X05',
    partnerSystem: 'S1 工艺管理 / S3 设备健康 / S4 安全防碰撞',
    roleInReq: '告警三维聚焦、立体电子围栏与6路多协议监控核查（支持HLS/WebRTC/未绑定诚实占位）及带参跳S1~S4',
    reuseRelation: '跨系统共享功能；同时支撑 R-D04、R-E08(EHMS)、R-S06(SCS)',
    statusLabel: '已上线 (真流直连)',
    actionLabel: '触发视频+联查核验',
  },
  {
    fnId: 'F-D06',
    fnName: '固定工艺演示播放 (SIM)',
    reqIds: 'R-D03',
    collabCode: '本系统演示',
    partnerSystem: '《B项目场站平面图.dwg》+ 工艺细化图',
    roleInReq: '显式标 SIM，支持散料(75°顺轨前倾入42m³料斗+7°斜槽+蓝色罐车流线)与钢材(20t磁吸/32t C型钩+黄色货车流线)自由跳步驻留',
    reuseRelation: '支撑 R-D03 模拟演示路径（与 F-D07 真实节点严格区分）',
    statusLabel: '已上线 (自由跳步)',
    actionLabel: '切换F-D06演示轨',
  },
  {
    fnId: 'F-D07',
    fnName: '真实任务节点接入与展示 (LIVE)',
    reqIds: 'R-D03 / R-P05',
    collabCode: '协作 X04',
    partnerSystem: 'S1 工艺管理系统 PSMS',
    roleInReq: '只读接入 S1 /api/plans 计划主账，1-based 工序节点与交接等待展示（缺失时显标 FALLBACK），带参跳 S1',
    reuseRelation: '跨系统共享功能；同时支撑 R-D03 与 PSMS R-P05(F-P13)',
    statusLabel: '已上线 (契约透传)',
    actionLabel: '切换F-D07真实轨',
  },
  {
    fnId: 'F-D08',
    fnName: '门户/总体看板只读接入与多区域隔离',
    reqIds: 'R-D05 / R-PUB01',
    collabCode: '协作 X11 (PPT第39页)',
    partnerSystem: 'B项目上位总体看板 + 统一门户',
    roleInReq: '支持新窗口/无框内嵌(?embed=1)及?deviceId/assetCode/alertId/taskId定位，三区域零泄漏与写请求405拦截',
    reuseRelation: '支撑 R-D05 统一入口与全系统只监不控红线',
    statusLabel: '已上线 (405硬拦截)',
    actionLabel: '打开只读韧性自检',
  },
]

export const DEFAULT_LIVE_TASKS: LiveTaskNodeItem[] = [
  {
    taskId: 'PSMS-SIM-01',
    planNo: 'PLN-ASH-SIM-001',
    cargoName: '散装粉煤灰专列（货1/货2线 20t集装箱×16 · 兜底演示）',
    tonnage: 512.0,
    processChain: 'BULK_CEMENT_FLYASH',
    processKind: 'bulk',
    steelSubMode: 'rebar_magnet',
    currentStepIndex: 2,
    stepIndex0: 1,
    totalSteps: 5,
    stepSource: 'FALLBACK_SIM',
    stepStatus: 'RUNNING',
    handoverWaitReason: '',
    assignedDevices: ['CR-BULK-02', 'TIPPER-02', 'ELV-02', 'SILO-09', 'LOADER-02'],
    focusDeviceId: 'TIPPER-02',
    sourceSystem: 'S1-PSMS 离线兜底演示',
    qualityCode: 'FALLBACK',
    contractNote: '【兜底演示数据】待接入 S1 真实 /api/plans 与工序回执；按 CAD A-A剖面执行 75° 顺轨前倾卸入地下 42m³ 锥斗',
    updatedAt: '离线推演',
  },
  {
    taskId: 'PSMS-SIM-02',
    planNo: 'PLN-REB-SIM-002',
    cargoName: 'HRB400E 螺纹钢专列（货3/货4线 07跨入库 · 兜底演示）',
    tonnage: 240.0,
    processChain: 'STEEL_REBAR_20T',
    processKind: 'steel',
    steelSubMode: 'rebar_magnet',
    currentStepIndex: 2,
    stepIndex0: 1,
    totalSteps: 5,
    stepSource: 'FALLBACK_SIM',
    stepStatus: 'HANDOVER_WAIT',
    handoverWaitReason: '【演示样例】跨间转接区：CR-02 门吊与 BC-07 室内桥吊防撞安全净空复核（待 S1 调度放行）',
    assignedDevices: ['CR-02', 'BC-07', 'WB-TRUCK-01'],
    focusDeviceId: 'CR-02',
    sourceSystem: 'S1-PSMS 离线兜底演示',
    qualityCode: 'FALLBACK',
    contractNote: '【兜底演示数据】展示 PPT 第40页“交接等待”交互路径；可一键带参跳 S1',
    updatedAt: '离线推演',
  },
  {
    taskId: 'PSMS-SIM-03',
    planNo: 'PLN-COIL-SIM-003',
    cargoName: '盘螺/卷材入库工单（03跨 32t C型钩 · 兜底演示）',
    tonnage: 192.0,
    processChain: 'STEEL_COIL_32T',
    processKind: 'steel',
    steelSubMode: 'coil_chook',
    currentStepIndex: 3,
    stepIndex0: 2,
    totalSteps: 5,
    stepSource: 'FALLBACK_SIM',
    stepStatus: 'RUNNING',
    handoverWaitReason: '',
    assignedDevices: ['CR-01', 'BC-03', 'WB-TRUCK-02'],
    focusDeviceId: 'BC-03',
    sourceSystem: 'S1-PSMS 离线兜底演示',
    qualityCode: 'FALLBACK',
    contractNote: '【兜底演示数据】32t C型卷材钩桥吊（03/06/09/13跨）跨内转运落位示意',
    updatedAt: '离线推演',
  },
  {
    taskId: 'PSMS-SIM-04',
    planNo: 'PLN-CEM-SIM-004',
    cargoName: 'P·O 42.5 水泥库底定量装车（SILO-01 · 兜底演示）',
    tonnage: 48.5,
    processChain: 'BULK_CEMENT_FLYASH',
    processKind: 'bulk',
    steelSubMode: 'rebar_magnet',
    currentStepIndex: 4,
    stepIndex0: 3,
    totalSteps: 5,
    stepSource: 'FALLBACK_SIM',
    stepStatus: 'RUNNING',
    handoverWaitReason: '',
    assignedDevices: ['SILO-01', 'LOADER-01', 'WB-TRUCK-01'],
    focusDeviceId: 'LOADER-01',
    sourceSystem: 'S1-PSMS + S2-WMS 离线兜底演示',
    qualityCode: 'FALLBACK',
    contractNote: '【兜底演示数据】关联 X07/X08 库底定量装车与 100t 汽车衡复核',
    updatedAt: '离线推演',
  },
]

export interface DtsFeedStatus {
  mode: DataSourceMode
  quality: DataQualityTag
  sourceLabel: string
  lastSyncAt: string
  errorNote: string
  regionId?: RegionCode
  upstreamCount?: number
  inboxEventsCount?: number
  liveTasks?: LiveTaskNodeItem[]
  storageLocations?: StorageLocationSummary[]
  safetySnapshot?: SafetyTwinSnapshotV6
}

export interface CrossSystemLink {
  key: 'S1' | 'S2' | 'S3' | 'S4'
  name: string
  url: string
  badge: string
}

export interface VendorControlSystem {
  id: 'CTRL-BULK' | 'CTRL-CRANE' | 'CTRL-TIPPER'
  name: string
  category: '外购厂家控制系统' | '合研装备控制系统'
  protocol: string
  boundDevices: string[]
  interlockSummary: string
  plcSignals: Array<{ tag: string; label: string; value: string; status: 'ok' | 'warn' }>
}

export const VENDOR_CONTROL_SYSTEMS: VendorControlSystem[] = [
  {
    id: 'CTRL-BULK',
    name: '散料智能入库 / 库底定量装车控制系统',
    category: '外购厂家控制系统',
    protocol: 'OPC UA / Profinet 只读镜像',
    boundDevices: ['ELV-01~04', 'SILO-01~40', 'LOADER-01~04'],
    interlockSummary: '42m³料斗低料位联锁 + 仓顶脉冲除尘压差联锁 + 库底伸缩溜管静电接地联锁',
    plcSignals: [
      { tag: 'DB101.ELV01_AMP', label: '1# 40m斗提机主电机电流', value: '312.4 A (正常)', status: 'ok' },
      { tag: 'DB101.SLIDE_AIR_KPA', label: '仓顶空气斜槽罗茨风机母管气压', value: '94.2 kPa', status: 'ok' },
      { tag: 'DB102.SILO01_RADAR', label: 'SILO-01 雷达料位计/高料位联锁', value: '20.8 m / 未触发高限', status: 'ok' },
      { tag: 'DB102.DUST_DP_KPA', label: '仓顶脉冲袋式除尘器压差', value: '1.22 kPa (反吹正常)', status: 'ok' },
      { tag: 'DB103.LOADER01_SPOUT', label: 'LOADER-01 散装头伸缩行程/底阀', value: '3.40 m 对接锁紧 / 闭环定量', status: 'ok' },
      { tag: 'DB103.TRUCK_GND_LOCK', label: '罐车静电接地夹与电子围栏回执', value: '接地电阻 1.8Ω · 围栏闭锁', status: 'ok' },
    ],
  },
  {
    id: 'CTRL-CRANE',
    name: '门式起重机 / 室内桥式起重机控制系统',
    category: '外购厂家控制系统',
    protocol: 'Modbus TCP / 工业以太网只读采集',
    boundDevices: ['CR-01~03', 'CR-BULK-01~03', 'BC-01~13'],
    interlockSummary: '同轨激光防撞测距 (预警15m/停机6m) + 大风防爬铁鞋联锁 + 跨间转接区防撞驻车',
    plcSignals: [
      { tag: 'PLC_CR02.GANTRY_X', label: 'CR-02 钢材门吊大车绝对编码器', value: 'X = 3737.0 m (转接位)', status: 'ok' },
      { tag: 'PLC_CR02.LASER_GAP', label: '同轨激光防撞测距仪 (CR-01↔CR-02)', value: '28.5 m (>15m 安全)', status: 'ok' },
      { tag: 'PLC_CR02.WIND_LOCK', label: '场站风速仪与防风铁鞋联锁', value: '4.2 m/s · 夹轨器释放', status: 'ok' },
      { tag: 'PLC_BC07.MAGNET_CUR', label: 'BC-07 20t电磁吸盘励磁电流/保磁', value: '38.6 A · 断电保磁使能', status: 'ok' },
      { tag: 'PLC_BC03.CHOOK_LOCK', label: 'BC-03 32t C型卷材吊具平衡梁锁销', value: '锁止到位 · 防摇开启', status: 'ok' },
      { tag: 'PLC_HANDOVER.BAY07', label: '钢筋库07跨跨间交接区光电联锁', value: '门吊撤离确认 · 允许桥吊进入', status: 'ok' },
    ],
  },
  {
    id: 'CTRL-TIPPER',
    name: '移动式集装箱翻箱机控制系统',
    category: '合研装备控制系统',
    protocol: 'S7-1500 Profinet 只读数据块',
    boundDevices: ['TIPPER-01~08', 'CONT-BULK-01'],
    interlockSummary: '门吊吊具离空闭锁 + 四角旋锁锁紧 + 西下前铰轴顺轨前倾 75° 正常 / 90° 最大极限 + 西端卸料口关闭复核',
    plcSignals: [
      { tag: 'TIP02.TWIST_LOCK', label: '集装箱四角液压旋锁状态', value: '4/4 锁紧闭锁 (允许前倾)', status: 'ok' },
      { tag: 'TIP02.TILT_ANGLE', label: '顺轨前倾双缸同步倾角传感器', value: '0.0° ~ 75.0° 正常工况 (最大90°)', status: 'ok' },
      { tag: 'TIP01.HYD_PRESS', label: '主液压站系统压力 / 油温', value: '16.8 MPa / 41.5 ℃', status: 'ok' },
      { tag: 'TIP01.VIBRATOR', label: '高频附着式振动拍打清箱电机', value: '间歇拍打模式 · 达交箱标准', status: 'ok' },
      { tag: 'TIP01.HATCH_CHECK', label: '集装箱尾门/卸料口关闭光电复核', value: '已关闭确认 · 允许翻转架回0°', status: 'ok' },
      { tag: 'TIP01.CRANE_CLEAR', label: 'CR-BULK-01 门吊吊具避让联锁', value: '吊具高 >16m · 翻箱区域净空', status: 'ok' },
    ],
  },
]

interface RemoteDeviceRow {
  device_id?: string
  id?: string
  device_name?: string
  name?: string
  ehms_asset_code?: string
  ehms_device_id?: string
  ehms_summary_status?: 'AVAILABLE' | 'STALE' | 'UNKNOWN'
  ehms_generated_at?: string | null
  ehms_valid_until?: string | null
  ehms_detail_url?: string | null
  status?: DeviceStatusCode
  health_score?: number | null
  health_level?: 'healthy' | 'attention' | 'risk' | 'critical' | 'stale' | 'unknown'
  active_alarm_count?: number
  risk_subsystem?: string
  predicted_rul_days?: number | null
  risk_reason?: string
  quality_code?: string
  source_system?: string
  data_source?: DataProvenance
  telemetry?: Partial<DeviceTelemetry>
}

interface RemoteAlertRow {
  id?: string
  level?: AlertItem['level']
  target_id?: string
  target_name?: string
  message?: string
  safety_distance_m?: number
  exception_id?: string
  task_id?: string
  event_id?: string
  detail_deep_link?: string
  coordinate_version?: string
  pose?: { x_m: number; y_m: number; z_m: number; accuracy_m?: number }
  source_system?: 'S4-SCS' | 'S3-EHMS' | 'S1-PSMS' | 'S2-WMS'
}

const VALID_STATUSES = new Set<DeviceStatusCode>(['ok', 'standby', 'fault', 'offline', 'maintenance'])

export const V4_TO_EHMS_ASSET_CODE: Record<string, string> = {
  'CR-01': 'EQ-CRANE-01',
  'CR-02': 'EQ-CRANE-02',
  'CR-03': 'EQ-CRANE-03',
  'CR-BULK-01': 'EQ-CRANE-04',
  'CR-BULK-02': 'EQ-CRANE-05',
  'CR-BULK-03': 'EQ-CRANE-06',
  'TIPPER-01': 'EQ-CONVEYOR-01',
  'TIPPER-02': 'EQ-CONVEYOR-02',
  'TIPPER-03': 'EQ-CONVEYOR-03',
  'TIPPER-04': 'EQ-CONVEYOR-04',
  'TIPPER-05': 'EQ-CONVEYOR-05',
  'TIPPER-06': 'EQ-CONVEYOR-06',
  'TIPPER-07': 'EQ-CONVEYOR-07',
  'TIPPER-08': 'EQ-CONVEYOR-08',
  'ELV-01': 'EQ-ELEVATOR-01',
  'ELV-02': 'EQ-ELEVATOR-02',
  'ELV-03': 'EQ-ELEVATOR-03',
  'ELV-04': 'EQ-ELEVATOR-04',
  'LOADER-01': 'EQ-VALVE-01',
  'LOADER-02': 'EQ-VALVE-02',
  'LOADER-03': 'EQ-VALVE-03',
  'LOADER-04': 'EQ-VALVE-04',
  'BC-01': 'EQ-BRIDGE-01',
  'BC-02': 'EQ-BRIDGE-02',
  'BC-03': 'EQ-BRIDGE-03',
  'BC-04': 'EQ-BRIDGE-04',
  'BC-05': 'EQ-BRIDGE-05',
  'BC-06': 'EQ-BRIDGE-06',
  'BC-07': 'EQ-BRIDGE-07',
  'BC-08': 'EQ-BRIDGE-08',
  'BC-09': 'EQ-BRIDGE-09',
  'BC-10': 'EQ-BRIDGE-10',
  'BC-11': 'EQ-BRIDGE-11',
  'BC-12': 'EQ-BRIDGE-12',
  'BC-13': 'EQ-BRIDGE-13',
  'BC-MECH-01': 'EQ-BRIDGE-MECH-01',
  'BC-MECH-02': 'EQ-BRIDGE-MECH-02',
  'WB-TRUCK-01': 'EQ-SCALE-01',
  'WB-TRUCK-02': 'EQ-SCALE-02',
  'WB-RAIL-01': 'EQ-SCALE-RAIL-01',
}

const EHMS_ASSET_TO_V4_ID: Record<string, string> = Object.fromEntries(
  Object.entries(V4_TO_EHMS_ASSET_CODE).map(([devId, assetCode]) => [assetCode.toUpperCase(), devId]),
)

/** 将 S3 EHMS 入站 ?assetCode= 或设备编码反向解析为三维对象 ID */
export function resolveDeviceIdFromAssetCode(code?: string | null): string {
  const raw = (code ?? '').trim()
  if (!raw) return ''
  const upper = raw.toUpperCase()
  return EHMS_ASSET_TO_V4_ID[upper] ?? raw
}

/** 韧性自检辅助：向只读网关发送 POST 验证服务端 HTTP 405 READONLY_SYSTEM 拦截 */
export async function probeReadonly405Guard(): Promise<{
  ok: boolean
  status: number
  code: string
  message: string
}> {
  const url = `${API_BASE_URL}/dts/devices`
  try {
    const resp = await fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ probe: 'dts_readonly_405_check' }),
    })
    let data: { code?: string; message?: string } = {}
    try {
      data = (await resp.json()) as { code?: string; message?: string }
    } catch {
      /* non-json body */
    }
    return {
      ok: resp.status === 405,
      status: resp.status,
      code: data.code ?? (resp.status === 405 ? 'READONLY_SYSTEM' : `HTTP_${resp.status}`),
      message: data.message ?? (resp.status === 405 ? '服务端强制拦截写操作（只监不控生效）' : '未返回预期 405 状态码'),
    }
  } catch (err) {
    return {
      ok: false,
      status: 0,
      code: 'GATEWAY_OFFLINE',
      message: err instanceof Error ? err.message : '只读网关未启动或不可达',
    }
  }
}

export function getPortalUrl(): string {
  const envPortal = import.meta.env.VITE_URL_PORTAL
  if (envPortal) return String(envPortal)
  return 'https://portal.bpoc.internal/'
}

export function getCrossSystemLinks(): CrossSystemLink[] {
  const env = import.meta.env
  const wmsBase = String(env.VITE_URL_S2 || 'https://wms.bpoc.internal/')
  const scsBase = String(env.VITE_URL_S4 || 'https://scs.bpoc.internal/')
  return [
    {
      key: 'S1',
      name: 'S1 装卸工艺管理系统',
      url: String(env.VITE_URL_S1 || 'https://psms.bpoc.internal/'),
      badge: '工艺调度',
    },
    {
      key: 'S2',
      name: 'S2 装卸区仓储管理系统 (WMS)',
      url: buildSsoStartUrl(wmsBase, 'WMS:dashboard'),
      badge: '仓位台账',
    },
    {
      key: 'S3',
      name: 'S3 设备健康与维护系统 (EHMS)',
      url: String(env.VITE_URL_S3 || 'https://ehms.bpoc.internal/ehm/'),
      badge: 'BOM健康',
    },
    {
      key: 'S4',
      name: 'S4 安全监控与联锁系统 (SCS)',
      url: buildSsoStartUrl(scsBase, 'SCS:overview'),
      badge: '防撞联锁',
    },
  ]
}

/**
 * EXT_PSMS_LNK / EXT_BIZ_LNK -> PSMS GYE073（SYS-I-14，严格对齐 04-DTS-数字孪生.md）
 * - 按任务联查：{工艺页面基址}/process/records?taskId=TL-GY000101&from=dts
 * - 按工艺异常联查：{工艺页面基址}/process/exceptions?exceptionId=YC-TEST-01&from=dts
 * - 绝不携带服务凭据；无有效 ID 时返回基址或禁止错跳
 */
export function buildPsmsTaskUrl(
  baseUrl: string,
  opts?: { taskId?: string; exceptionId?: string },
): string {
  const exceptionId = opts?.exceptionId?.trim()
  const taskId = opts?.taskId?.trim()
  if (exceptionId) {
    return buildPsmsExceptionJumpUrl(baseUrl, exceptionId, 'PSMS') ?? baseUrl
  }
  if (taskId) {
    return buildPsmsRecordJumpUrl(baseUrl, taskId) ?? baseUrl
  }
  return baseUrl
}

/**
 * EXT_BIZ_LNK -> PSMS GYE073 按工艺异常联查专用深链
 * 输出：{工艺页面基址}/process/exceptions?exceptionId=YC-TEST-01&from=dts
 */
export function buildPsmsExceptionUrl(baseUrl: string, exceptionId?: string): string {
  return buildPsmsExceptionJumpUrl(baseUrl, exceptionId, 'PSMS') ?? baseUrl
}

/**
 * 按当前告警上下文解析 PSMS GYE073 跳转深链：
 * 1. 告警携带 exceptionId（且非仓储归属异常）-> 按工艺异常联查 (/process/exceptions?exceptionId=...&from=dts)
 * 2. 否则携带告警关联 taskId 或当前在途任务 taskId -> 按任务联查 (/process/records?taskId=...&from=dts)
 */
export function buildPsmsAlertUrl(
  baseUrl: string,
  alert?: Pick<AlertItem, 'id' | 'exceptionId' | 'taskId' | 'interlockReceipt'> | null,
  fallbackTaskId?: string,
): string {
  if (alert?.interlockReceipt?.sourceSystem === 'S2-WMS') {
    return baseUrl
  }
  const explicitExId = alert?.exceptionId?.trim()
  if (explicitExId) {
    return buildPsmsExceptionUrl(baseUrl, explicitExId)
  }
  if (alert?.interlockReceipt?.sourceSystem === 'S1-PSMS' && alert.id) {
    const stripped = alert.id.replace(/^PSMS-/i, '').trim()
    if (stripped) {
      return buildPsmsExceptionUrl(baseUrl, stripped)
    }
  }
  const taskId = alert?.taskId?.trim() || fallbackTaskId?.trim()
  return buildPsmsTaskUrl(baseUrl, { taskId })
}

export { buildWmsLocationUrl } from './wmsJumpUrl'

const FORBIDDEN_CREDENTIAL_PARAMS = ['token', 'jwt', 'access_token', 'id_token', 'authorization', 'password', 'secret']

/**
 * EXT_EHMS_LNK / X-E-LNK（SYS-I-14，对齐 2026-12-02 EHMS 一期确认口径）
 * 优先级：
 *   1. 若一期 GET /api/ehm/v1/devices/{code}/health-summary 返回 detailUrl，直接同源安全解析复用（不附令牌/账号）
 *   2. 否则按设备详情跳转（EHMS 当前使用 asset 参数，而非 assetCode），不猜具体故障
 */
export function buildEhmsAssetUrl(
  baseUrl: string,
  deviceId?: string,
  opts?: { detailUrl?: string | null; ehmsDeviceId?: string | null },
): string {
  try {
    const originFallback =
      typeof window !== 'undefined' && window.location?.origin ? window.location.origin : 'https://ehms.bpoc.internal'
    const ehmsBase = new URL(baseUrl || 'https://ehms.bpoc.internal/ehm/', originFallback)
    const rawDetail = opts?.detailUrl?.trim()
    let u: URL

    if (rawDetail) {
      const candidate = new URL(rawDetail, ehmsBase.origin)
      if (candidate.origin === ehmsBase.origin) {
        u = candidate
      } else {
        u = new URL('/ehm/', ehmsBase.origin)
      }
      if (!u.searchParams.get('from')) u.searchParams.set('from', 'dts')
    } else {
      u = new URL(ehmsBase.href)
      if (!u.pathname.includes('/ehm')) {
        u.pathname = `${u.pathname.replace(/\/+$/, '')}/ehm/`
      }
      const targetAsset = opts?.ehmsDeviceId?.trim() || (deviceId ? (V4_TO_EHMS_ASSET_CODE[deviceId] ?? deviceId) : '')
      if (targetAsset) {
        u.searchParams.set('page', 'asset-detail')
        u.searchParams.set('asset', targetAsset)
      }
      u.searchParams.set('from', 'dts')
    }

    for (const key of FORBIDDEN_CREDENTIAL_PARAMS) {
      u.searchParams.delete(key)
    }
    return u.href
  } catch {
    return baseUrl
  }
}

/**
 * 格式化 EHMS 健康分显示：严格区分 AVAILABLE / STALE / UNKNOWN，绝不以 0 分或绿灯兜底
 */
export function formatEhmsScoreText(
  ehms?: { healthScore: number | null; healthLevel?: string; summaryStatus?: 'AVAILABLE' | 'STALE' | 'UNKNOWN' } | null,
): string {
  if (!ehms) return '--'
  if (ehms.summaryStatus === 'STALE' || ehms.healthLevel === 'stale') return '评估已过期'
  if (ehms.summaryStatus === 'UNKNOWN' || ehms.healthLevel === 'unknown') return '暂无评估'
  if (ehms.healthScore == null || !Number.isFinite(ehms.healthScore)) return '--'
  return `${ehms.healthScore} 分`
}

/**
 * EXT_SCS_LNK <-> API_SCS_EX_EVENT_LNK（SYS-I-14，2026-12-01 冻结契约）
 * 主域：https://scs.bpoc.internal，统一经 SSO 免登入口 https://scs.bpoc.internal/sso/start（page=SCS:overview）
 * 深链放在 next 参数中，由 EdgeBridge 完成换票后直接落到目标告警页：
 *   1. 若 SYS-I-13 报文已下发 detail_deep_link，基于 SCS 主域解析同源路径并补齐 source=dts
 *   2. 否则按标准模板拼接 /safety/alerts?eventId={eventId}&source=dts[&taskId=...][&traceId=...]
 *   3. 无 eventId 时回退携带 deviceId / zoneId 与 source=dts
 */
export function buildScsAlertUrl(
  baseUrl: string,
  opts?: {
    eventId?: string
    alertId?: string
    detailDeepLink?: string
    taskId?: string
    traceId?: string
    deviceId?: string
    zoneId?: string
  },
): string {
  try {
    const originFallback =
      typeof window !== 'undefined' && window.location?.origin ? window.location.origin : 'https://scs.bpoc.internal'
    const scsBase = new URL(baseUrl || 'https://scs.bpoc.internal/', originFallback)
    const rawDeep = opts?.detailDeepLink?.trim()
    let u: URL

    if (rawDeep) {
      const candidate = new URL(rawDeep, scsBase.origin)
      // 安全防线：仅允许相对路径或同源 SCS 域名，严禁开放重定向
      if (candidate.origin === scsBase.origin) {
        u = candidate
      } else {
        u = new URL('/safety/alerts', scsBase.origin)
      }
      if (!u.searchParams.get('source')) u.searchParams.set('source', 'dts')
      if (opts?.taskId?.trim() && !u.searchParams.get('taskId')) u.searchParams.set('taskId', opts.taskId.trim())
      if (opts?.traceId?.trim() && !u.searchParams.get('traceId')) u.searchParams.set('traceId', opts.traceId.trim())
    } else {
      u = new URL('/safety/alerts', scsBase.origin)
      const resolvedEventId = opts?.eventId?.trim() || opts?.alertId?.trim()
      if (resolvedEventId) {
        u.searchParams.set('eventId', resolvedEventId)
      }
      u.searchParams.set('source', 'dts')
      if (opts?.taskId?.trim()) u.searchParams.set('taskId', opts.taskId.trim())
      if (opts?.traceId?.trim()) u.searchParams.set('traceId', opts.traceId.trim())
      if (!resolvedEventId && opts?.deviceId?.trim()) u.searchParams.set('deviceId', opts.deviceId.trim())
      if (!resolvedEventId && opts?.zoneId?.trim()) u.searchParams.set('zoneId', opts.zoneId.trim())
    }

    for (const key of FORBIDDEN_CREDENTIAL_PARAMS) {
      u.searchParams.delete(key)
    }
    const nextPath = u.pathname + (u.search ? u.search : '')
    return buildSsoStartUrl(scsBase.origin, 'SCS:overview', nextPath, 'https://scs.bpoc.internal')
  } catch {
    return 'https://scs.bpoc.internal/sso/start?page=SCS%3Aoverview'
  }
}

/**
 * 按当前告警上下文构造 S4-SCS 深链（优先采用 SYS-I-13 下发的 detail_deep_link 与 eventId）
 */
export function buildScsEventDeepLink(
  baseUrl: string,
  alert?: Pick<AlertItem, 'id' | 'eventId' | 'detailDeepLink' | 'taskId' | 'targetId' | 'interlockReceipt'> | null,
  fallback?: { deviceId?: string; taskId?: string; traceId?: string },
): string {
  const isScs = alert?.interlockReceipt?.sourceSystem === 'S4-SCS'
  const explicitEventId = alert?.eventId?.trim() || (isScs && alert?.id ? alert.id.trim() : undefined)
  return buildScsAlertUrl(baseUrl, {
    detailDeepLink: alert?.detailDeepLink,
    eventId: explicitEventId,
    taskId: alert?.taskId ?? fallback?.taskId,
    traceId: fallback?.traceId,
    deviceId: alert?.targetId ?? fallback?.deviceId,
  })
}

export function getStorageSummaryForTarget(
  targetId: string,
  remoteList?: StorageLocationSummary[],
): StorageLocationSummary | null {
  if (!targetId) return null
  const normalizedId = targetId.startsWith('BC-') && !targetId.startsWith('BC-MECH')
    ? targetId.replace('BC-', 'REBAR-BAY-')
    : targetId === 'LOADER-01'
      ? 'SILO-01'
      : targetId === 'LOADER-02'
        ? 'SILO-09'
        : targetId === 'LOADER-03'
          ? 'SILO-17'
          : targetId === 'LOADER-04'
            ? 'SILO-25'
            : targetId

  const found = remoteList?.find((item) => item.locationId === normalizedId)
  if (found) return found

  if (normalizedId.startsWith('SILO-')) {
    const num = Number.parseInt(normalizedId.replace('SILO-', ''), 10) || 1
    const isCement = num <= 8
    const tons = isCement ? 2180 + (num * 95) % 680 : 1940 + (num * 83) % 820
    const ratio = Number((tons / 3000).toFixed(4))
    return {
      locationId: normalizedId,
      locationCode: getSiloCodeForIndex(num),
      phase: num <= 40 ? 'PHASE1_ACTIVE' : 'PHASE2_RESERVED',
      category: num <= 40 ? (isCement ? 'CEMENT_SILO' : 'FLYASH_SILO') : 'PHASE2_RESERVED_SILO',
      materialName: isCement ? 'P·O 42.5 散装水泥' : 'Ⅰ级散装粉煤灰',
      batchNo: 'SIM-IDENTITY-20261123',
      availableTon: tons,
      bookStockTons: tons,
      capacityTon: 3000,
      fillRatio: ratio,
      levelMeters: null,
      physicalLevelM: null,
      bookDataSource: 'FALLBACK_SIM',
      physicalLevelSource: 'UNBOUND_NO_SENSOR',
      highLevelWarning: ratio >= 0.85,
      lowLevelWarning: ratio <= 0.15,
      sourceSystem: 'S2-WMS (协作X08)',
      dataSource: 'FALLBACK_SIM',
      qualityCode: 'SIM',
      updatedAt: new Date().toLocaleTimeString('zh-CN', { hour12: false }),
    }
  }

  if (normalizedId.startsWith('REBAR-BAY-')) {
    const num = Number.parseInt(normalizedId.replace('REBAR-BAY-', ''), 10) || 1
    const isChook = is32tChookBay(num)
    const tons = 920 + (num * 110) % 760
    const ratio = Number((tons / 1800).toFixed(4))
    return {
      locationId: normalizedId,
      locationCode: `STEEL-BAY-${String(num).padStart(2, '0')}`,
      phase: 'PHASE1_ACTIVE',
      category: 'STEEL_BAY',
      materialName: isChook ? '盘螺/热轧卷钢 (32t C型钩跨)' : 'HRB400E 螺纹钢 (20t电磁吸盘跨)',
      batchNo: `SIM-IDENTITY-20261123-B${String(num).padStart(2, '0')}`,
      availableTon: tons,
      bookStockTons: tons,
      capacityTon: 1800,
      fillRatio: ratio,
      levelMeters: null,
      physicalLevelM: null,
      bookDataSource: 'FALLBACK_SIM',
      physicalLevelSource: 'UNBOUND_NO_SENSOR',
      stackLayers: Math.max(1, Math.round(ratio * 6)),
      highLevelWarning: ratio >= 0.85,
      lowLevelWarning: ratio <= 0.15,
      sourceSystem: 'S2-WMS (协作X08)',
      dataSource: 'FALLBACK_SIM',
      qualityCode: 'SIM',
      updatedAt: new Date().toLocaleTimeString('zh-CN', { hour12: false }),
    }
  }

  return null
}

export class DtsDataService {
  private timer: ReturnType<typeof setInterval> | null = null
  private mode: DataSourceMode = 'offline_sim'
  private regionId: RegionCode = 'SHEN_TIE'
  private wsRegistered = false
  private tickCount = 0
  private latestLiveTasks: LiveTaskNodeItem[] = structuredClone(DEFAULT_LIVE_TASKS)
  private latestStorageLocations: StorageLocationSummary[] = buildDefaultStorageSnapshotV6('SHEN_TIE')
  private latestSafetySnapshot: SafetyTwinSnapshotV6 = buildDefaultSafetySnapshotV6('SHEN_TIE')

  private readonly deviceStore: ReturnType<typeof useDeviceStore>
  private readonly alertStore: ReturnType<typeof useAlertStore>
  private readonly onStatus?: (status: DtsFeedStatus) => void

  constructor(
    deviceStore: ReturnType<typeof useDeviceStore>,
    alertStore: ReturnType<typeof useAlertStore>,
    onStatus?: (status: DtsFeedStatus) => void,
    initialRegionId?: RegionCode,
  ) {
    this.deviceStore = deviceStore
    this.alertStore = alertStore
    this.onStatus = onStatus
    if (initialRegionId) {
      this.regionId = initialRegionId
    } else if (typeof window !== 'undefined') {
      const q = new URL(window.location.href).searchParams.get('regionId')
      if (q === 'SHEN_TIE' || q === 'XIZANG_TIE' || q === 'WUHAN_TIE') {
        this.regionId = q
      }
    }
  }

  getRegionId(): RegionCode {
    return this.regionId
  }

  setRegionId(nextRegion: RegionCode) {
    if (this.regionId === nextRegion) return
    this.regionId = nextRegion
    this.alertStore.clear()
    this.latestStorageLocations = buildDefaultStorageSnapshotV6(nextRegion)
    this.latestSafetySnapshot = buildDefaultSafetySnapshotV6(nextRegion)
    if (this.mode === 'realtime_readonly') {
      void this.pollReadOnlyDatabase()
    } else {
      this.emitStatus(this.mode, 'SIM', `离线工艺仿真推演（${this.regionId}）`)
    }
  }

  seedInitial() {
    this.deviceStore.batchUpdate(
      MOCK_EQUIPMENT.map((item) => buildDefaultDeviceSnapshot(item.id, item.name, item.status)),
    )
    this.emitStatus(this.mode, this.mode === 'offline_sim' ? 'SIM' : 'FALLBACK', '本地 V4 台账已就绪')
  }

  setMode(nextMode: DataSourceMode) {
    this.mode = nextMode
    if (this.timer) {
      this.stop()
      this.start(nextMode)
    } else {
      this.emitStatus(nextMode, nextMode === 'offline_sim' ? 'SIM' : 'FALLBACK', '数据源已切换')
    }
  }

  start(mode: DataSourceMode = this.mode, intervalMs = 4500) {
    this.stop()
    this.mode = mode
    this.seedInitial()

    if (mode === 'realtime_readonly') {
      void this.pollReadOnlyDatabase()
      if (WS_URL) {
        wsClient.connect()
        if (!this.wsRegistered) {
          this.wsRegistered = true
          wsClient.on<RemoteDeviceRow>('device.status', (msg) => {
            if (this.mode !== 'realtime_readonly') return
            const payload = msg.data
            const id = payload?.device_id ?? payload?.id
            if (id && payload?.status && VALID_STATUSES.has(payload.status)) {
              this.deviceStore.updateDevice(id, payload.status)
              this.emitStatus('realtime_readonly', 'GOOD', 'WS 实时推流（只读）')
            }
          })
        }
      }
      this.timer = setInterval(() => void this.pollReadOnlyDatabase(), intervalMs)
      return
    }

    this.emitStatus('offline_sim', 'SIM', '离线工艺仿真推演（B项目场站平面图.dwg）')
    this.timer = setInterval(() => this.stepOfflineSimulation(), intervalMs)
  }

  stop() {
    if (this.timer) clearInterval(this.timer)
    this.timer = null
    if (this.mode === 'realtime_readonly') wsClient.close()
  }

  private async pollReadOnlyDatabase() {
    try {
      const qs = `?regionId=${encodeURIComponent(this.regionId)}`
      const [overviewRes, devRes, alertRes, safetyRes] = await Promise.all([
        restClient
          .get<{
            inbox_events_count?: number
            upstream?: Record<string, unknown>
            region_note?: string
            tasks?: LiveTaskNodeItem[]
            storage?: StorageLocationSummary[]
            safety?: SafetyTwinSnapshotV6
          }>(`/dts/overview${qs}`, { timeout: 3500 })
          .catch(() => null),
        restClient.get<{ items?: RemoteDeviceRow[]; source?: string; region_note?: string } | RemoteDeviceRow[]>(`/dts/devices${qs}`, { timeout: 3500 }),
        restClient.get<{ items?: RemoteAlertRow[]; source?: string } | RemoteAlertRow[]>(`/dts/alerts${qs}`, { timeout: 3500 }),
        restClient.get<SafetyTwinSnapshotV6>(`/dts/safety${qs}`, { timeout: 3500 }).catch(() => null),
      ])
      const devRows = Array.isArray(devRes) ? devRes : (devRes.items ?? [])
      const alertRows = Array.isArray(alertRes) ? alertRes : (alertRes.items ?? [])
      if (overviewRes?.tasks && Array.isArray(overviewRes.tasks) && overviewRes.tasks.length > 0) {
        this.latestLiveTasks = overviewRes.tasks
      } else if (this.regionId !== 'SHEN_TIE') {
        this.latestLiveTasks = []
      } else {
        this.latestLiveTasks = structuredClone(DEFAULT_LIVE_TASKS)
      }
      this.latestStorageLocations = normalizeStorageListV6(overviewRes?.storage, this.regionId)
      this.latestSafetySnapshot = normalizeSafetySnapshotV6(safetyRes ?? overviewRes?.safety, this.regionId)
      if (devRows.length > 0) {
        this.deviceStore.batchUpdate(
          devRows
            .filter((r) => Boolean(r.device_id ?? r.id))
            .map((r) => {
              const id = String(r.device_id ?? r.id)
              const name = String(r.device_name ?? r.name ?? id)
              const status = r.status && VALID_STATUSES.has(r.status) ? r.status : 'ok'
              const base = buildDefaultDeviceSnapshot(id, name, status)
              return {
                ...base,
                telemetry: r.telemetry ? { ...base.telemetry!, ...r.telemetry } : base.telemetry,
                ehms:
                  r.ehms_summary_status || r.health_score !== undefined || r.health_level
                    ? (() => {
                        const isUnavailable =
                          r.ehms_summary_status === 'STALE' ||
                          r.ehms_summary_status === 'UNKNOWN' ||
                          r.health_level === 'stale' ||
                          r.health_level === 'unknown' ||
                          r.health_score === null
                        const numericScore = !isUnavailable && typeof r.health_score === 'number' ? r.health_score : null
                        const resolvedLevel =
                          r.ehms_summary_status === 'STALE' || r.health_level === 'stale'
                            ? 'stale'
                            : r.ehms_summary_status === 'UNKNOWN' || r.health_level === 'unknown' || numericScore == null
                              ? 'unknown'
                              : (r.health_level ??
                                (numericScore < 65
                                  ? 'critical'
                                  : numericScore < 76
                                    ? 'risk'
                                    : numericScore < 86
                                      ? 'attention'
                                      : 'healthy'))
                        return {
                          ...base.ehms!,
                          healthScore: numericScore,
                          healthLevel: resolvedLevel,
                          summaryStatus: r.ehms_summary_status,
                          generatedAt: r.ehms_generated_at ?? null,
                          validUntil: r.ehms_valid_until ?? null,
                          detailUrl: r.ehms_detail_url ?? null,
                          ehmsDeviceId: r.ehms_device_id ?? r.ehms_asset_code ?? null,
                          activeAlarmCount: r.active_alarm_count ?? 0,
                          dataSource: r.data_source ?? base.ehms!.dataSource,
                          riskSubsystem: r.risk_subsystem ?? base.ehms!.riskSubsystem,
                          // 未校准的剩余寿命严禁展示虚假天数
                          predictedRulDays: r.predicted_rul_days === undefined ? null : r.predicted_rul_days,
                          riskReason: r.risk_reason ?? base.ehms!.riskReason,
                        }
                      })()
                    : base.ehms,
              }
            }),
        )
      }
      if (alertRows.length === 0 && this.regionId !== 'SHEN_TIE') {
        this.alertStore.clear()
      }
      for (const a of alertRows.slice(0, 5)) {
        if (a.message) {
          this.alertStore.addAlert({
            id: a.id ?? `DB-${Date.now()}`,
            level: a.level ?? 'warning',
            targetId: a.target_id ?? 'CR-02',
            targetName: a.target_name ?? '现场设备',
            message: a.message,
            exceptionId: a.exception_id,
            taskId: a.task_id,
            eventId: a.event_id,
            detailDeepLink: a.detail_deep_link,
            coordinateVersion: a.coordinate_version,
            pose: a.pose
              ? {
                  xM: a.pose.x_m,
                  yM: a.pose.y_m,
                  zM: a.pose.z_m,
                  accuracyM: a.pose.accuracy_m,
                }
              : undefined,
            interlockReceipt: {
              sourceSystem: a.source_system ?? 'S4-SCS',
              safetyDistanceM: a.safety_distance_m,
              actions:
                a.source_system === 'S1-PSMS'
                  ? ['大屏弹窗', '转S1装卸工艺管理处置']
                  : a.level === 'critical'
                    ? ['声光报警', '大屏弹窗', '联锁停机']
                    : ['声光报警', '大屏弹窗'],
            },
          })
        }
      }
      const sourceMeta = !Array.isArray(devRes) && devRes.source ? ` · ${devRes.source}` : ''
      const regionNote = !Array.isArray(devRes) && devRes.region_note ? ` (${devRes.region_note})` : ''
      const upstreamCount = overviewRes?.upstream ? Object.keys(overviewRes.upstream).length : undefined
      const inboxCount = overviewRes?.inbox_events_count
      this.emitStatus(
        'realtime_readonly',
        'GOOD',
        `只读底座 (/api/v1/dts · ${this.regionId})${sourceMeta}${regionNote}`,
        '',
        upstreamCount,
        inboxCount,
      )
    } catch (err) {
      this.stepOfflineSimulation()
      const reason = err instanceof Error ? err.message : '后端网关离线'
      this.emitStatus('realtime_readonly', 'FALLBACK', `库接口不可达 (${reason}) · 已降级本地推演`, reason)
    }
  }

  private stepOfflineSimulation() {
    this.tickCount += 1
    const allIds = MOCK_EQUIPMENT.map((e) => e.id)
    const idx = this.tickCount % allIds.length
    const targetId = allIds[idx]
    const nextStatus: DeviceStatusCode = this.tickCount % 7 === 0 ? 'maintenance' : this.tickCount % 5 === 0 ? 'standby' : 'ok'
    this.deviceStore.updateDevice(targetId, nextStatus, {
      windSpeedMps: Number((3.4 + ((this.tickCount * 7) % 15) * 0.25).toFixed(1)),
    })

    if (this.tickCount % 3 === 1) {
      this.alertStore.addAlert({
        id: `SCS-SIM-${this.tickCount}`,
        level: 'warning',
        targetId: 'TIPPER-01',
        targetName: '1# 移动翻箱机 / 门吊防碰撞',
        message: 'CR-BULK-01 与 TIPPER-01 协同作业区安全距离 13.6m（<15m 预警线，正常避让中）',
        interlockReceipt: {
          sourceSystem: 'S4-SCS',
          safetyDistanceM: 13.6,
          actions: ['声光报警', '大屏弹窗', '信息通知'],
        },
      })
    }
    if (this.mode === 'offline_sim') {
      this.emitStatus('offline_sim', 'SIM', '本地工艺仿真推演（B项目场站平面图.dwg）')
    }
  }

  private emitStatus(
    mode: DataSourceMode,
    quality: DataQualityTag,
    sourceLabel: string,
    errorNote = '',
    upstreamCount?: number,
    inboxEventsCount?: number,
  ) {
    this.onStatus?.({
      mode,
      quality,
      sourceLabel,
      lastSyncAt: new Date().toLocaleTimeString('zh-CN', { hour12: false }),
      errorNote,
      regionId: this.regionId,
      upstreamCount,
      inboxEventsCount,
      liveTasks: this.latestLiveTasks,
      storageLocations: this.latestStorageLocations,
      safetySnapshot: this.latestSafetySnapshot,
    })
  }
}
