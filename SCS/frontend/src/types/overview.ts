export type MarkerState = 'normal' | 'warning' | 'danger' | 'offline'
export type AlertLevel = '紧急' | '严重' | '预警' | '一般'

export type ZoneRiskStatus = 'NORMAL' | 'IN_DANGER' | 'IN_BUFFER' | 'PENDING_REVIEW' | 'BUFFER_RECOVERING'

export interface PersonnelPoint {
  id: string
  name: string
  jobNo?: string | undefined
  bracelet?: string | undefined
  braceletId?: string | undefined
  team: string
  status: '在线' | '离线' | '未知'
  positioningQuality?: string | undefined
  braceletStatus?: string | undefined
  lastUpdated?: string | undefined
  /** 服务端接收定位上报的 ISO 时间，与台账更新时间和风险覆盖无关。 */
  reportedAt?: string | undefined
  positionSource?: 'live' | 'snapshot' | 'expired' | 'unknown' | undefined
  battery: number
  area: string
  risk: '正常' | '关注' | '高风险'
  state: MarkerState
  x: number
  y: number
  /** 风险状态是否来自位置风险状态机 */
  liveOverlay?: boolean
  zoneStatus?: ZoneRiskStatus | undefined
  zoneStatusLabel?: string | undefined
  zoneFence?: string | undefined
  zoneRecoverInSeconds?: number | undefined
  zoneReviewRequired?: boolean | undefined
  zoneLastReviewBy?: string | undefined
  zoneLastReviewAt?: string | undefined
}

export interface EquipmentPoint {
  id: string
  name: string
  type: 'crane' | 'tipper' | 'vehicle' | 'camera' | 'device'
  state: MarkerState
  x: number
  y: number
  /** 风险状态是否来自真实未关闭 Alert（LIVE RISK OVERLAY） */
  liveOverlay?: boolean
  /** 东西向（X 轴）尺寸（米） */
  lengthM?: number | undefined
  /** 南北向（Y 轴）尺寸（米） */
  widthM?: number | undefined
  /** 设备实时作业状态（如：作业中 / 运行中 / 待机 / 停机） */
  status?: string | undefined
  /** 龙门吊实时吊钩高度（米，可选） */
  hookHeight?: number | undefined
  /** 地面车辆/设备实时高度（米，可选） */
  vehicleHeight?: number | undefined
}

export type CollisionPairState = 'normal' | 'warning' | 'danger' | 'uncertain' | 'mitigated'

export interface MapCollisionPair {
  id: string
  fromId: string
  toId: string
  distance?: number | undefined
  relSpeed?: number | undefined
  direction?: string | undefined
  risk: string
  state: CollisionPairState
  radarDown: boolean
  alertId?: string | undefined
  live?: boolean | undefined
  lateralOffset?: number | undefined
  verticalClearance?: number | undefined
  hookHeight?: number | undefined
  vehicleHeight?: number | undefined
  collinear?: boolean | undefined
  ttcSeconds?: number | undefined
  mitigationCode?: string | undefined
  mitigationLabel?: string | undefined
}

export interface OverviewAlert {
  id: string
  title: string
  level: AlertLevel
  summary: string
  time: string
  area: string
  objectName: string
  status: string
  timeline: Array<{ time: string; title: string; detail: string }>
}

// ---------- 后端 Overview DTO（adapter 转换前的原始结构） ----------

export interface OverviewSummaryDto {
  onDuty: number
  deviceOnline: number
  deviceTotal: number
  activeAlerts: number
  processingAlerts: number
  urgentAlerts: number
  severeAlerts: number
  pendingAi: number
  riskyDevices: number
  onDutyDemo: boolean
  deviceDemo: boolean
  riskyDevicesDemo: boolean
}

export interface OverviewMapDto {
  baseDemo: boolean
  liveOverlay: boolean
  simulatorEnabled?: boolean | undefined
  people: PersonnelPoint[]
  equipment: EquipmentPoint[]
  fences: Array<{
    id: string
    name: string
    tone: string
    kind?: string | undefined
    status?: string | undefined
    bufferDistance?: number | undefined
    dynamicActive?: boolean | undefined
    activeReason?: string | undefined
    linkedDeviceIds?: string[] | undefined
    area: string
    polygon: Array<{ x: number; y: number }>
    holes?: Array<Array<{ x: number; y: number }>> | undefined
  }>
  collisionPairs?: MapCollisionPair[] | undefined
}

export interface OverviewTrendDto {
  demo: boolean
  points: Array<{ label: string; total: number; high: number }>
}

export interface OverviewDistributionDto {
  items: Array<{ type: string; count: number }>
}
