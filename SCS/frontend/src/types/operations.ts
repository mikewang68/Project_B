/** 运维监控 + 云边断网自治：类型定义（全部前端 Mock） */

/** 健康态：正常(绿) / 降级(橙) / 故障(红) / 离线(灰) / 未启用(浅灰) */
export type HealthState = 'normal' | 'degraded' | 'fault' | 'offline' | 'disabled'

/** 云边链路：在线 / 链路异常 / 中心连接中断 / 恢复中 */
export type CloudLink = 'online' | 'link-error' | 'disconnected' | 'recovering'

/** 边缘节点 */
export interface EdgeNode {
  id: string
  name: string
  ip: string
  online: boolean
  /** 自治模式（中心断网后边缘继续运行） */
  autonomy: boolean
  /** 后端节点状态的健康态与中文 */
  state: HealthState
  statusLabel: string
  cloudConnected: boolean
  /** 通信延迟 ms；以下运行指标为 null 均表示未上报 */
  latencyMs: number | null
  cpu: number | null
  memory: number | null
  /** 缓存占用 % */
  storage: number | null
  /** 缓存事件数 */
  cacheEvents: number
  ruleVersion: string
  platformVersion: string
  /** 超过告警阈值的时间偏差 ms；null 表示没有异常（正常或未上报，见 clockOffsetMs） */
  timeOffsetMs: number | null
  /** 节点上报的原始偏差 ms；null 表示未上报 */
  clockOffsetMs: number | null
  /** 最后一次心跳时间（ISO）；null 表示未上报 */
  lastHeartbeat: string | null
  /** 显示为在线、但心跳超时时的提醒；空串表示不用提醒。只作提示，不影响在线状态与统计 */
  heartbeatWarning: string
  localEventCount: number
  /** 台账当前记录的全部异常；空串表示没有记录 */
  currentIssue: string
}

/** 感知设备 */
export interface OpsDevice {
  id: string
  name: string
  kind: DeviceKind
  state: HealthState
  issue: string
  edgeId: string
  area?: string | undefined
  /** 台账最近一次更新 / 上报时间（ISO）；空表示从未上报 */
  lastSeen?: string | null | undefined
  /** 通信延迟，目前只有边缘节点上报 */
  latencyMs?: number | null | undefined
}

export type DeviceKind = '摄像头' | '雷达' | '定位基站' | 'PLC接口' | '声光设备' | '防碰撞监视' | '边缘节点'

export interface DeviceCategory {
  kind: DeviceKind
  total: number
  devices: OpsDevice[]
}

/** 关键接口 */
export interface OpsInterface {
  id: string
  name: string
  state: HealthState
  latencyMs: number | null
  /** 按真实次数算出的成功率 %；null 表示没有可统计的记录 */
  successRate: number | null
  /** 后端给出的状态说明；空串表示没有 */
  message: string
  /** 最近一次检查时间（ISO）；null 表示还没检查过 */
  lastCheck: string | null
  /** 是否中心侧接口（断网后不可达） */
  cloudSide: boolean
}

/** 运维异常 Feed */
export interface OpsEvent {
  id: string
  time: string
  level: 'info' | 'warning' | 'degraded' | 'fault' | 'offline'
  target: string
  text: string
}

/** 本地缓存 / 待补传事件 */
export interface LocalEvent {
  id: string
  type: string
  node: string
  time: string
  risk: '一般' | '预警' | '严重' | '紧急'
  status: '待补传' | '补传中' | '已补传' | '重复'
  /** 唯一编号，用于恢复后去重 */
  dedupKey: string
  /** 补传成功或判重后关联的统一告警编号 */
  alertId?: string
  /** 边缘本地处置链路结果 */
  localActions: string[]
}

/** 恢复流程步骤 */
export interface RecoveryStep {
  key: string
  label: string
  state: 'wait' | 'running' | 'done' | 'fail'
  detail: string
}

export const HEALTH_LABEL: Record<HealthState, string> = {
  normal: '正常',
  degraded: '降级',
  fault: '故障',
  offline: '离线',
  disabled: '未启用',
}

/** 断网期间能力可用性清单 */
export const AUTONOMY_CAPABILITIES: { name: string; available: boolean; note: string }[] = [
  { name: '人员定位', available: true, note: '本地可用' },
  { name: '电子围栏', available: true, note: '本地规则继续生效' },
  { name: '设备防碰撞', available: true, note: '本地可用' },
  { name: '紧急联动', available: true, note: '本地可用' },
  { name: '告警记录', available: true, note: '本地缓存' },
  { name: '规则修改', available: false, note: '暂停远程发布' },
  { name: '统计分析', available: false, note: '数据可能延迟' },
]

export const DEVICE_KIND_ORDER: DeviceKind[] = ['摄像头', '雷达', '定位基站', 'PLC接口', '声光设备']

/** 本地风险事件模板池 */
export const LOCAL_RISK_POOL: { type: string; risk: LocalEvent['risk']; actions: string[] }[] = [
  { type: '人员进入危险区域', risk: '紧急', actions: ['本地风险判定', '现场声光提醒', '推送紧急防护告警通知（非停机指令）', '本地事件记录'] },
  { type: '设备距离风险', risk: '严重', actions: ['本地风险判定', '司机提醒', '减速请求', '本地事件记录'] },
  { type: '未佩戴安全帽', risk: '预警', actions: ['本地 AI 判定', '现场语音提醒', '本地事件记录'] },
  { type: '人员异常滞留', risk: '严重', actions: ['本地风险判定', '手环提醒', '通知现场安全员', '本地事件记录'] },
]
