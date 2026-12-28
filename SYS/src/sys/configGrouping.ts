/**
 * SYS 五大业务系统统一参数配置：分类 Tab、参数归属识别、输入元数据与预置模板（V23 MVP）
 * 规则：
 * - 五大业务系统 = PSMS / WMS / EHMS / SCS / DTS（P37 口径，不含 SYS/IAM 管理底座）；
 * - 视频与大模型作为跨系统公共能力提供专属分类 Tab；
 * - 平台底座自身（security./session./sys./monitor.）归入“平台基础与监测” Tab；
 * - 归属识别优先按 key 前缀，兼容 config_group 中文名称，不修改 owner_app_code。
 */
import type { ConfigType, SysConfigItem } from './types'

export type ConfigTabValue = 'ALL' | 'WMS' | 'SCS' | 'PSMS' | 'EHMS' | 'DTS' | 'VIDEO' | 'AI' | 'PLATFORM'

export interface ConfigTabDef {
  value: ConfigTabValue
  label: string
  badgePrefix?: string
  hint: string
}

export const CONFIG_TABS: ConfigTabDef[] = [
  { value: 'ALL', label: '全部参数', hint: '显示当前作用域全部配置项' },
  { value: 'WMS', label: 'WMS 仓储', badgePrefix: 'wms.', hint: '钢材跨数、每跨库位数与库存阈值参数' },
  { value: 'SCS', label: 'SCS 安全', badgePrefix: 'scs.', hint: '告警推送级别阈值与安全联动参数' },
  { value: 'PSMS', label: 'PSMS 工艺', badgePrefix: 'psms.', hint: '工艺作业与工序配置参数' },
  { value: 'EHMS', label: 'EHMS 设备健康', badgePrefix: 'ehms.', hint: '设备健康监测、诊断与点检参数' },
  { value: 'DTS', label: 'DTS 数字孪生', badgePrefix: 'dts.', hint: '数字孪生刷新频率与可视化联动参数' },
  { value: 'VIDEO', label: '视频监控', badgePrefix: 'video.', hint: '多路宫格、子/主码流码率与录像留存策略参数' },
  { value: 'AI', label: '大模型参数', badgePrefix: 'ai.llm.', hint: '本地大模型地址、模型、采样参数与提示词模板（密钥仅存引用名）' },
  { value: 'PLATFORM', label: '平台基础与监测', hint: 'SYS 自身基础设置、安全策略、会话策略与运行监测参数' },
]

const BUSINESS_SUBSYS_PREFIXES: Array<[string, ConfigTabValue]> = [
  ['wms.', 'WMS'],
  ['scs.', 'SCS'],
  ['psms.', 'PSMS'],
  ['ehms.', 'EHMS'],
  ['dts.', 'DTS'],
]

const PREFIX_TO_TAB: Array<[string, ConfigTabValue]> = [
  ['video.', 'VIDEO'],
  ['ai.llm.', 'AI'],
  ['ai.', 'AI'],
  ...BUSINESS_SUBSYS_PREFIXES,
]

export function classifyConfigTab(item: Pick<SysConfigItem, 'key' | 'group'>): ConfigTabValue {
  const key = (item.key || '').toLowerCase()
  for (const [prefix, tab] of PREFIX_TO_TAB) {
    if (key.startsWith(prefix)) return tab
  }
  const group = item.group || ''
  if (/视频监控/.test(group) || /^\s*VIDEO/i.test(group)) return 'VIDEO'
  if (/大模型|AI/i.test(group)) return 'AI'
  if (/WMS|仓储/.test(group)) return 'WMS'
  if (/SCS|安全参数/.test(group)) return 'SCS'
  if (/PSMS|工艺/.test(group)) return 'PSMS'
  if (/EHMS|设备/.test(group)) return 'EHMS'
  if (/DTS|孪生/.test(group)) return 'DTS'
  return 'PLATFORM'
}

export function filterConfigsForTab<T extends Pick<SysConfigItem, 'key' | 'group'>>(items: T[], tab: ConfigTabValue): T[] {
  if (tab === 'ALL') return items
  return items.filter((it) => classifyConfigTab(it) === tab)
}

/** 是否为多行提示词/长文本配置项（textarea 类型，或提示词命名的 string 项）。 */
export function isLongTextConfig(item: Pick<SysConfigItem, 'key' | 'type' | 'group'>): boolean {
  if (item.type === ('textarea' as ConfigType)) return true
  const key = (item.key || '').toLowerCase()
  return key.includes('prompt') || key.endsWith('remarktemplate')
}

export interface NumberBounds {
  min: number
  max: number
  precision: number
  step: number
}

export function numberBoundsForConfig(item: Pick<SysConfigItem, 'key'>): NumberBounds {
  const key = (item.key || '').toLowerCase()
  if (key.includes('temperature')) return { min: 0, max: 2, precision: 2, step: 0.1 }
  if (key.includes('severealertthresholdm')) return { min: 0.5, max: 50, precision: 1, step: 0.5 }
  if (key.endsWith('thresholdm')) return { min: 0.5, max: 100, precision: 1, step: 0.5 }
  if (key.includes('ttlseconds')) return { min: 5, max: 300, precision: 0, step: 1 }
  if (key.includes('spancount') || key.includes('slotsperspan')) {
    return { min: 1, max: 30, precision: 0, step: 1 }
  }
  if (key.includes('grid')) return { min: 1, max: 16, precision: 0, step: 1 }
  if (key.includes('retentiondays') || key.includes('timeout') || key.includes('interval') || key.endsWith('ms') || key.endsWith('sec')) {
    return { min: 1, max: 8640000, precision: 0, step: 1 }
  }
  if (key.includes('bitrate') || key.includes('mbps')) return { min: 0.5, max: 100, precision: 1, step: 0.5 }
  return { min: 0, max: 1000000, precision: 0, step: 1 }
}

/** 子系统专属可选附加提示词（如 ehms.ai.systemPrompt）允许留空，代表无额外指引。 */
export function isOptionalEmptyConfig(item: Pick<SysConfigItem, 'key' | 'type'>): boolean {
  const key = (item.key || '').trim().toLowerCase()
  return item.type === ('textarea' as ConfigType) && (key === 'ehms.ai.systemprompt' || key.endsWith('.ai.systemprompt'))
}

/** 保存前客户端预校验，提前拦截明显非法值减少半保存。 */
export function validateConfigDraftValue(item: SysConfigItem, value: string): string | null {
  if (value === null || value === undefined || (String(value).trim() === '' && !isOptionalEmptyConfig(item))) {
    return `「${item.label}」的值不能为空`
  }
  if (item.type === 'number') {
    const n = Number(value)
    if (!Number.isFinite(n)) return `「${item.label}」必须是有效数字`
    const b = numberBoundsForConfig(item)
    if (b.precision === 0 && !Number.isInteger(n)) return `「${item.label}」必须为整数`
    if (n < b.min || n > b.max) return `「${item.label}」建议在 ${b.min}~${b.max} 范围内`
  }
  if (item.type === 'textarea' && value.length > 4000) {
    return `「${item.label}」长文本长度不能超过 4000 字符`
  }
  if (item.type === 'string' && value.length > 500) {
    return `「${item.label}」文本长度不能超过 500 字符`
  }
  if (item.type === 'select' && item.options && item.options.length > 0 && !item.options.includes(value)) {
    return `「${item.label}」取值不在允许选项内`
  }
  return null
}

export interface ConfigPresetTemplate {
  key: string
  label: string
  group: string
  type: ConfigType
  value: string
  options?: string[]
  unit?: string
  remark?: string
}

/** 一键预置/补齐全量标准参数目录（只补缺不覆盖已有值）。 */
export const PRESET_TEMPLATES_BY_TAB: Record<string, ConfigPresetTemplate[]> = {
  WMS: [
    { key: 'wms.steel.spanCount', label: '钢材跨数量（跨位数）', group: '仓储参数(WMS)', type: 'number', value: '13', unit: '跨', remark: '一期默认13跨（REBAR-BAY-01..13）；跨/库位主数据安全调整由WMS确认后执行' },
    { key: 'wms.steel.slotsPerSpan', label: '每跨标准库位数量', group: '仓储参数(WMS)', type: 'number', value: '10', unit: '个/跨', remark: '默认每跨10个存储位；有库存或流水的库位只停用不物理删除' },
    { key: 'wms.inventory.alertExpireDays', label: '物料超期存放告警阈值天数', group: '仓储参数(WMS)', type: 'number', value: '30', unit: '天', remark: '钢材及散料库存超期预警阈值' },
  ],
  SCS: [
    { key: 'scs.alarm.pushMinLevel', label: 'SCS告警推送最低级别', group: '安全参数(SCS)', type: 'select', value: 'WARNING', options: ['INFO', 'WARNING', 'SERIOUS', 'CRITICAL'], remark: '已确认映射：INFO=提示(low)/WARNING=一般(medium)/SERIOUS=重要(high)/CRITICAL=紧急(critical)；SCS消费侧兼容NORMAL/WARNING/SEVERE/URGENT' },
    { key: 'scs.dts.pushMinLevel', label: '推送DTS三维弹窗最低告警级别', group: '安全参数(SCS)', type: 'select', value: 'WARNING', options: ['INFO', 'WARNING', 'SERIOUS', 'CRITICAL'], remark: '低于该级别只记录列表不触发三维大屏强制弹窗' },
    { key: 'scs.collision.distance.warningThresholdM', label: '防碰撞预警距离阈值', group: '安全参数(SCS)', type: 'number', value: '10.0', unit: '米', remark: '范围 0.5~100m，须满足 urgent < severe <= warning' },
    { key: 'scs.collision.distance.severeThresholdM', label: '防碰撞严重距离阈值', group: '安全参数(SCS)', type: 'number', value: '6.0', unit: '米', remark: '范围 0.5~100m，须满足 urgent < severe <= warning' },
    { key: 'scs.collision.distance.urgentThresholdM', label: '防碰撞紧急距离阈值', group: '安全参数(SCS)', type: 'number', value: '3.0', unit: '米', remark: '范围 0.5~100m，须满足 urgent < severe <= warning' },
    { key: 'scs.collision.distance.severeAlertThresholdM', label: '防碰撞严重告警触发距离', group: '安全参数(SCS)', type: 'number', value: '5.4', unit: '米', remark: '范围 0.5~50m（支持小数）' },
    { key: 'scs.personnel.position.ttlSeconds', label: '人员定位状态有效时长 TTL', group: '安全参数(SCS)', type: 'number', value: '30', unit: '秒', remark: '范围 5~300s，超期判定定位点位失效/离线' },
  ],
  PSMS: [
    { key: 'psms.plan.defaultDispatchMode', label: '工艺任务默认派发模式', group: '工艺参数(PSMS)', type: 'select', value: 'AUTO_SPLIT', options: ['AUTO_SPLIT', 'MANUAL_CONFIRM'], remark: '默认工序分解派发方式（供 PSMS 后端按需拉取）' },
  ],
  EHMS: [
    { key: 'ehms.monitor.offlineThresholdSec', label: '设备离线判定超时时间', group: '设备参数(EHMS)', type: 'number', value: '45', unit: '秒', remark: '设备心跳/最后上报状态时间戳超时阈值（仅作在线状态展示参考，不覆盖测点质量或停机判据）' },
    { key: 'ehms.ai.systemPrompt', label: 'EHMS 专属 AI 辅助分析提示词（可选附加指引）', group: '设备参数(EHMS)', type: 'textarea', value: '', remark: '0~4000字，默认空（无额外指引）；不反向覆盖EHMS输出约束、证据要求与人工复核规则' },
  ],
  DTS: [
    { key: 'dts.realtime.pollIntervalMs', label: 'DTS只读数据轮询间隔', group: '孪生参数(DTS)', type: 'number', value: '5000', unit: '毫秒', remark: '现场局域网默认 5000ms（≤2s 刷新需上游≤1s 推送前提）' },
  ],
  VIDEO: [
    { key: 'video.live.defaultGrid', label: '视频监控默认宫格数', group: '视频监控参数(VIDEO)', type: 'select', value: '8', options: ['1', '4', '8', '9'], unit: '路', remark: '大屏默认8路（4x2）同屏集中展示' },
    { key: 'video.live.profile', label: '宫格预览默认码流档位', group: '视频监控参数(VIDEO)', type: 'select', value: 'SUB', options: ['SUB', 'MAIN'], remark: '宫格统一用子码流(SUB)，双击放大单路自动切主码流(MAIN)' },
    { key: 'video.stream.preferProtocol', label: '视频拉流首选协议', group: '视频监控参数(VIDEO)', type: 'select', value: 'WEBRTC', options: ['WEBRTC', 'HTTP_FLV', 'HLS'], remark: '满足低延时首选WebRTC(H.264, GOP<=2s)，HLS作降级兜底' },
    { key: 'video.stream.subBitrateMbps', label: '子码流建议码率(中等清晰度)', group: '视频监控参数(VIDEO)', type: 'number', value: '2', unit: 'Mbps', remark: '推荐720p H.264 1.5~2Mbps；32路连续录15天约10.37TB' },
    { key: 'video.stream.mainBitrateMbps', label: '主码流建议码率(事件增强)', group: '视频监控参数(VIDEO)', type: 'number', value: '4', unit: 'Mbps', remark: '推荐1080p H.264 3~4Mbps' },
    { key: 'video.stream.gopSec', label: '关键帧间隔 GOP 上限', group: '视频监控参数(VIDEO)', type: 'number', value: '2', unit: '秒', remark: 'GOP<=2s 保障低延迟切换与快速定位' },
    { key: 'video.record.mode', label: '录像策略模式', group: '视频监控参数(VIDEO)', type: 'select', value: 'SUB_CONT_MAIN_EVENT', options: ['SUB_CONT_MAIN_EVENT', 'SUB_CONT_ONLY', 'MAIN_CONT_ONLY'], remark: '默认子码流连续+事件主码流增强；物理写入由NVR执行' },
    { key: 'video.record.retentionDays', label: '录像建议留存天数', group: '视频监控参数(VIDEO)', type: 'number', value: '15', unit: '天', remark: '默认15天（可切30天）；落现场NVR监控盘' },
    { key: 'video.record.preEventSec', label: '事件前录像回溯窗口', group: '视频监控参数(VIDEO)', type: 'number', value: '15', unit: '秒', remark: '复用SCS复盘窗口前15秒' },
    { key: 'video.record.postEventSec', label: '事件后录像持续窗口', group: '视频监控参数(VIDEO)', type: 'number', value: '30', unit: '秒', remark: '复用SCS复盘窗口后30秒' },
  ],
  AI: [
    { key: 'ai.llm.baseUrl', label: '本地AI大模型推理服务地址', group: '大模型参数(AI)', type: 'string', value: 'http://llm.bpoc.internal:8000/v1', remark: '非密占位地址；上线后请改为本地推理服务实际 OpenAI 兼容内网端点' },
    { key: 'ai.llm.model', label: '本地AI大模型模型标识', group: '大模型参数(AI)', type: 'string', value: 'qwen-local', remark: '模型名称/别名，以本地推理服务注册名为准' },
    { key: 'ai.llm.temperature', label: '大模型采样温度 temperature', group: '大模型参数(AI)', type: 'number', value: '0.2', remark: '范围 0.0~2.0，工业诊断建议偏低' },
    { key: 'ai.llm.maxTokens', label: '大模型最大输出 Token 数', group: '大模型参数(AI)', type: 'number', value: '1000', unit: 'tokens', remark: '建议 256~8192；调大时需同步放大超时' },
    { key: 'ai.llm.timeoutMs', label: '大模型调用超时时间', group: '大模型参数(AI)', type: 'number', value: '60000', unit: '毫秒', remark: '实测AI动态生成常需12~20s，超时须大于实测时间' },
    { key: 'ai.llm.apiKeyRef', label: '大模型密钥引用名（不存密钥本体）', group: '大模型参数(AI)', type: 'string', value: 'ENV_AI_API_KEY', remark: '仅写环境变量名或K8s Secret键名；API Key本体留Secret/env' },
    { key: 'ai.llm.systemPrompt', label: 'AI辅助分析系统提示词模板', group: '大模型参数(AI)', type: 'textarea', value: '你是铁路货运装卸作业辅助分析助手。仅依据系统提供的结构化数据作答，结论须注明依据的数据项；输出须包含候选原因、检查建议与置信说明，严禁直接生成或下发任何设备控制指令，最终结论由授权人员复核确认。', remark: '统一提示词模板真源（支持长文本编辑）；消费方拉取失败回退本地默认' },
  ],
}

export function missingPresetsForTab(existingKeys: Set<string>, tab: ConfigTabValue): ConfigPresetTemplate[] {
  const all = Object.values(PRESET_TEMPLATES_BY_TAB).flat()
  const target = tab === 'ALL' ? all : (PRESET_TEMPLATES_BY_TAB[tab] || [])
  return target.filter((t) => !existingKeys.has(t.key))
}
