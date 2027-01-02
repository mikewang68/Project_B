/**
 * SYS 五大业务系统统一参数配置：A/B/C 三级动态分类、公共目录 Tab、结构化表格编辑器元数据与预置模板（V23.2）
 * 规则：
 * - 五大业务系统 = PSMS / WMS / EHMS / SCS / DTS（不含 SYS/IAM 管理底座）；
 * - 新增「公共目录 (public.*)」Tab 统一治理跨系统共享字典与 TRUST 国密存证清单；
 * - A/B/C 三级分层：A类热生效 / B类公共目录(禁单子系统拆裂、禁物理删) / C类有状态拓扑(两阶段安全落库)；
 * - 归属识别优先按 key 前缀，兼容 config_group 中文名称，不修改 owner_app_code。
 */
import type { ConfigType, SysConfigItem } from './types'

export type ConfigTabValue = 'ALL' | 'PUBLIC' | 'WMS' | 'SCS' | 'PSMS' | 'EHMS' | 'DTS' | 'VIDEO' | 'AI' | 'PLATFORM'
export type ConfigTierCode = 'A' | 'B' | 'C'

export interface ConfigTierMeta {
  tier: ConfigTierCode
  label: string
  tagType: 'success' | 'primary' | 'warning'
  hint: string
}

export interface ConfigTabDef {
  value: ConfigTabValue
  label: string
  badgePrefix?: string
  hint: string
}

export const CONFIG_TABS: ConfigTabDef[] = [
  { value: 'ALL', label: '全部参数', hint: '显示当前作用域全部配置项' },
  { value: 'PUBLIC', label: '公共目录 (public.*)', badgePrefix: 'public.', hint: '跨系统共享货种、工位、设备品类、等待原因与国密存证清单（禁单子系统拆裂）' },
  { value: 'WMS', label: 'WMS 仓储', badgePrefix: 'wms.', hint: '钢材跨数、散料筒仓期望态（两阶段落库）与高低料位/堆垛阈值' },
  { value: 'SCS', label: 'SCS 安全', badgePrefix: 'scs.', hint: '告警推送级别、防碰撞距离、同轨门吊间距与 AI 置信度参数' },
  { value: 'PSMS', label: 'PSMS 工艺', badgePrefix: 'psms.', hint: '工艺派发模式、共享资源冲突裁决时限、排程间隔与回执超时阈值' },
  { value: 'EHMS', label: 'EHMS 设备健康', badgePrefix: 'ehms.', hint: '设备健康评分黄/红分级线、点检周期与离线超时参数' },
  { value: 'DTS', label: 'DTS 数字孪生', badgePrefix: 'dts.', hint: '数字孪生轮询频率、渲染画质档位与默认图层显隐热联动参数' },
  { value: 'VIDEO', label: '视频监控', badgePrefix: 'video.', hint: '多路宫格、动态摄像头点位、子/主码流与 MP4 切片策略参数' },
  { value: 'AI', label: '大模型参数', badgePrefix: 'ai.llm.', hint: '本地大模型地址、模型、采样参数与提示词模板（密钥仅存加密表/引用名）' },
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
  ['public.', 'PUBLIC'],
  ['audit.trust.', 'PUBLIC'],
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
  if (/公共目录|PUBLIC|存证|TRUST/i.test(group)) return 'PUBLIC'
  if (/视频监控/.test(group) || /^\s*VIDEO/i.test(group)) return 'VIDEO'
  if (/大模型|AI/i.test(group)) return 'AI'
  if (/WMS|仓储/.test(group)) return 'WMS'
  if (/SCS|安全参数/.test(group)) return 'SCS'
  if (/PSMS|工艺/.test(group)) return 'PSMS'
  if (/EHMS|设备/.test(group)) return 'EHMS'
  if (/DTS|孪生/.test(group)) return 'DTS'
  return 'PLATFORM'
}

const TIER_C_KEYS = new Set([
  'wms.steel.spancount',
  'wms.steel.slotsperspan',
  'wms.silo.totalcount',
  'wms.silo.zonesjson',
])

/** 判定配置项所属 A/B/C 动态分级（A类热生效 / B类公共目录 / C类两阶段安全落库）。 */
export function classifyConfigTier(item: Pick<SysConfigItem, 'key'>): ConfigTierMeta {
  const k = (item.key || '').trim().toLowerCase()
  if (TIER_C_KEYS.has(k)) {
    return {
      tier: 'C',
      label: 'C类·两阶段落库',
      tagType: 'warning',
      hint: '有状态物理拓扑期望态：由主责业务系统预览差异并核查在库实账后事务安全落库，禁物理删有货仓/位',
    }
  }
  if (k.startsWith('public.') || k === 'video.camera.mappingsjson' || k === 'audit.trust.enabledEventTypesJson'.toLowerCase()) {
    return {
      tier: 'B',
      label: 'B类·公共目录',
      tagType: 'primary',
      hint: '跨系统共享编码目录：支持可视化表格编辑，已有编码仅可停用（enabled=false）禁物理删，禁单子系统拆裂',
    }
  }
  return {
    tier: 'A',
    label: 'A类·热生效',
    tagType: 'success',
    hint: '无状态运行阈值/策略开关：保存后各子系统 2~30 秒内免重启热生效',
  }
}

export function isPublicSharedKey(key: string): boolean {
  return (key || '').trim().toLowerCase().startsWith('public.')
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

export interface VideoCameraMappingItem {
  cameraCode: string
  nameZh: string
  nameEn: string
  areaCode: string
  deviceCodes: string[]
  enabled: boolean
  cadX?: number
  cadY?: number
  cadZ?: number
}

export const DEFAULT_VIDEO_CAMERA_MAPPINGS: VideoCameraMappingItem[] = [
  { cameraCode: 'CAM-01', nameZh: '东大门进出通道全景球机', nameEn: 'East Gate Panoramic PTZ', areaCode: 'EAST_GATE', deviceCodes: ['WB-TRUCK-01', 'WB-TRUCK-02'], enabled: true, cadX: 4570, cadY: 1644, cadZ: 9.2 },
  { cameraCode: 'CAM-02', nameZh: '1# 移动翻箱卸料室 AI 监控', nameEn: 'Tipper Shed #1 AI Camera', areaCode: 'TIPPER_WORKZONE', deviceCodes: ['TIPPER-01', 'CR-BULK-01'], enabled: true, cadX: 3798, cadY: 1515, cadZ: 10.5 },
  { cameraCode: 'CAM-03', nameZh: '水泥筒仓库底散装通道枪机', nameEn: 'Cement Silo Bottom Loading', areaCode: 'SILO_LOADING', deviceCodes: ['SILO-01', 'LOADER-01'], enabled: true, cadX: 3748, cadY: 1568, cadZ: 8.8 },
  { cameraCode: 'CAM-04', nameZh: '钢筋库 07 跨装车通道高清监控', nameEn: 'Rebar Bay 07 Loading Lane', areaCode: 'REBAR_HANDOVER', deviceCodes: ['BC-07', 'CR-02'], enabled: true, cadX: 3726, cadY: 1720, cadZ: 11.2 },
  { cameraCode: 'CAM-05', nameZh: '货4线轨道衡与钢材门吊高位球机', nameEn: 'Track H4 Rail Scale & Gantry', areaCode: 'REBAR_HANDOVER', deviceCodes: ['CR-01', 'CR-02', 'WB-RAIL-01'], enabled: true, cadX: 3705, cadY: 1624, cadZ: 16.5 },
  { cameraCode: 'CAM-06', nameZh: '综合办公楼广场与汽车衡全景球机', nameEn: 'Office Plaza & Truck Scale', areaCode: 'EAST_GATE', deviceCodes: ['WB-TRUCK-01'], enabled: true, cadX: 4458, cadY: 1650, cadZ: 12.8 },
  { cameraCode: 'CAM-07', nameZh: '2# 散料翻箱棚与斗提机高位监控', nameEn: 'Bulk Tipper Shed #2 & Elevator', areaCode: 'TIPPER_WORKZONE', deviceCodes: ['TIPPER-02', 'ELV-01'], enabled: true, cadX: 3862, cadY: 1528, cadZ: 12.4 },
  { cameraCode: 'CAM-08', nameZh: '粉煤灰一区筒仓北侧定量装车监控', nameEn: 'Fly Ash Silo Zone 1 Loading', areaCode: 'SILO_LOADING', deviceCodes: ['SILO-09', 'LOADER-02'], enabled: true, cadX: 3816, cadY: 1582, cadZ: 9.6 },
]

export const DEFAULT_PUBLIC_CARGO_TYPES = [
  { cargoCode: 'REBAR', nameZh: '定尺螺纹钢', nameEn: 'Deformed Steel Rebar', bizDomain: 'STEEL', defaultUnit: '吨', densityTonPerM3: 7.85, enabled: true },
  { cargoCode: 'WIRE_ROD', nameZh: '盘螺/热轧卷钢', nameEn: 'Wire Rod / Hot Rolled Coil', bizDomain: 'STEEL', defaultUnit: '吨', densityTonPerM3: 7.85, enabled: true },
  { cargoCode: 'FLY_ASH', nameZh: '散装粉煤灰', nameEn: 'Bulk Fly Ash', bizDomain: 'BULK', defaultUnit: '吨', densityTonPerM3: 0.95, enabled: true },
  { cargoCode: 'CEMENT', nameZh: '散装水泥', nameEn: 'Bulk Cement', bizDomain: 'BULK', defaultUnit: '吨', densityTonPerM3: 1.35, enabled: true },
]

export const DEFAULT_PUBLIC_WORKSTATIONS = [
  { stationCode: 'TRACK-H3', nameZh: '货3股道（钢材辅线）', areaCode: 'REBAR_HANDOVER', bizDomain: 'STEEL', trackNo: '货3', allowedEquipmentPrefixes: ['CR'], enabled: true },
  { stationCode: 'TRACK-H4', nameZh: '货4股道（钢材主卸车线）', areaCode: 'REBAR_HANDOVER', bizDomain: 'STEEL', trackNo: '货4', allowedEquipmentPrefixes: ['CR', 'WB'], enabled: true },
  { stationCode: 'STEEL-UNLOAD-ZONE', nameZh: '钢材门吊联吊卸车区', areaCode: 'REBAR_HANDOVER', bizDomain: 'STEEL', trackNo: '货4', allowedEquipmentPrefixes: ['CR'], enabled: true },
  { stationCode: 'STEEL-APRON-NORTH', nameZh: '钢筋库北侧连贯转接月台', areaCode: 'REBAR_HANDOVER', bizDomain: 'STEEL', trackNo: '月台', allowedEquipmentPrefixes: ['CR', 'BC'], enabled: true },
  { stationCode: 'BULK-TIPPER-BAY', nameZh: '散料移动翻箱卸料工位（货1/货2）', areaCode: 'TIPPER_WORKZONE', bizDomain: 'BULK', trackNo: '货2', allowedEquipmentPrefixes: ['CR-BULK', 'TIPPER', 'ELV'], enabled: true },
  { stationCode: 'EAST-GATE-WEIGH', nameZh: '东大门双向计量通道（WB-01/02）', areaCode: 'EAST_GATE', bizDomain: 'COMMON', trackNo: '东门', allowedEquipmentPrefixes: ['WB'], enabled: true },
]

export const DEFAULT_PUBLIC_EQUIPMENT_TYPES = [
  { typeCode: 'CR', nameZh: '40t 轨道式门式起重机', prefix: 'CR-', bizDomain: 'STEEL', glbTemplateKey: 'gantry_crane_40t', enabled: true },
  { typeCode: 'BC', nameZh: '钢筋库室内桥式起重机', prefix: 'BC-', bizDomain: 'STEEL', glbTemplateKey: 'bridge_crane_20t', enabled: true },
  { typeCode: 'TIPPER', nameZh: '移动式集装箱翻箱机', prefix: 'TIPPER-', bizDomain: 'BULK', glbTemplateKey: 'mobile_tipper_75deg', enabled: true },
  { typeCode: 'ELV', nameZh: '40m 垂直斗式提升机', prefix: 'ELV-', bizDomain: 'BULK', glbTemplateKey: 'bucket_elevator_40m', enabled: true },
  { typeCode: 'SILO', nameZh: '3000T 散料钢板筒仓', prefix: 'SILO-', bizDomain: 'BULK', glbTemplateKey: 'silo_3000t', enabled: true },
  { typeCode: 'LOADER', nameZh: '库底定量散装机', prefix: 'LOADER-', bizDomain: 'BULK', glbTemplateKey: 'silo_loader', enabled: true },
  { typeCode: 'WB', nameZh: '100t 汽车衡/轨道衡', prefix: 'WB-', bizDomain: 'COMMON', glbTemplateKey: 'weighbridge_100t', enabled: true },
]

export const DEFAULT_PUBLIC_WAIT_REASONS = [
  { reasonCode: 'CRANE_WAIT_CONTAINER', nameZh: '吊等箱（门吊等待集装箱/平车对位）', category: 'HANDOVER', enabled: true },
  { reasonCode: 'CONTAINER_WAIT_STATION', nameZh: '箱等工位（翻箱工位/月台占用）', category: 'HANDOVER', enabled: true },
  { reasonCode: 'SILO_OR_BAY_FULL', nameZh: '仓位已满（高料位/满库阻断）', category: 'STORAGE', enabled: true },
  { reasonCode: 'EQUIPMENT_FAULT', nameZh: '设备故障或计划检修封锁', category: 'EQUIPMENT', enabled: true },
  { reasonCode: 'LANE_OCCUPIED', nameZh: '股道或场内通道占用等待', category: 'TRAFFIC', enabled: true },
]

export const DEFAULT_WMS_SILO_ZONES = [
  { zoneCode: 'CEMENT-ZONE-1', nameZh: '水泥筒仓区（1~8号仓）', startSiloNo: 1, endSiloNo: 8, cargoCode: 'CEMENT', capacityTon: 3000, enabled: true },
  { zoneCode: 'FLYASH-ZONE-1', nameZh: '粉煤灰一区（9~24号仓）', startSiloNo: 9, endSiloNo: 24, cargoCode: 'FLY_ASH', capacityTon: 3000, enabled: true },
  { zoneCode: 'FLYASH-ZONE-2', nameZh: '粉煤灰二区（25~40号仓）', startSiloNo: 25, endSiloNo: 40, cargoCode: 'FLY_ASH', capacityTon: 3000, enabled: true },
]

export const DEFAULT_AUDIT_TRUST_EVENTS = [
  { eventType: 'WORKORDER_CANCEL_OR_REASSIGN', nameZh: '工艺工单撤销/改派', subsystemScope: 'PSMS', requireReceipt: true, enabled: true },
  { eventType: 'INVENTORY_STOCKTAKE_ADJUST', nameZh: '仓储库存盘点/账实调整', subsystemScope: 'WMS', requireReceipt: true, enabled: true },
  { eventType: 'STEEL_OR_SILO_LAYOUT_APPLY', nameZh: '钢材跨位/散料筒仓拓扑变更落库', subsystemScope: 'WMS', requireReceipt: true, enabled: true },
  { eventType: 'INTERLOCK_OVERRIDE_RELEASE', nameZh: '安全联锁越界放行/旁路审批', subsystemScope: 'SCS', requireReceipt: true, enabled: true },
  { eventType: 'SYS_CRITICAL_CONFIG_CHANGE', nameZh: '平台关键阈值/公共目录配置变更', subsystemScope: 'SYS', requireReceipt: true, enabled: true },
]

export const DEFAULT_DTS_LAYER_VISIBILITY: Record<string, boolean> = {
  storage: false,
  health: true,
  safety: false,
  routeGuides: false,
  plannedZones: true,
  cadOverlay: false,
}

export const DTS_LAYER_SWITCH_META: Array<{ key: string; label: string }> = [
  { key: 'storage', label: 'S2 仓储料位/筒仓环' },
  { key: 'health', label: 'S3 设备健康状态点' },
  { key: 'safety', label: 'S4 安全围栏与视场锥' },
  { key: 'routeGuides', label: '黄/蓝货车单向引导线' },
  { key: 'plannedZones', label: '规划缓建区建筑' },
  { key: 'cadOverlay', label: '2D CAD 矢量底图线' },
]

export interface StructuredColumnDef {
  prop: string
  label: string
  kind: 'text' | 'number' | 'select' | 'csv' | 'boolean'
  width?: number
  required?: boolean
  options?: string[]
  placeholder?: string
  min?: number
  max?: number
  step?: number
}

export interface StructuredJsonTableSchema {
  key: string
  title: string
  codeProp: string
  maxItems: number
  columns: StructuredColumnDef[]
  createEmptyRow: (nextIdx: number) => Record<string, unknown>
}

export const STRUCTURED_JSON_SCHEMAS: Record<string, StructuredJsonTableSchema> = {
  'public.cargo.typesjson': {
    key: 'public.cargo.typesJson',
    title: '全站货种标准目录 (public.cargo.typesJson)',
    codeProp: 'cargoCode',
    maxItems: 100,
    columns: [
      { prop: 'cargoCode', label: '货种编码', kind: 'text', width: 130, required: true, placeholder: '如 TIMBER' },
      { prop: 'nameZh', label: '中文名称', kind: 'text', width: 150, required: true, placeholder: '如 矿粉/原木' },
      { prop: 'nameEn', label: '英文名称', kind: 'text', width: 160, placeholder: 'English Name' },
      { prop: 'bizDomain', label: '业务域', kind: 'select', width: 110, required: true, options: ['STEEL', 'BULK', 'COMMON'] },
      { prop: 'defaultUnit', label: '单位', kind: 'text', width: 80, placeholder: '吨' },
      { prop: 'densityTonPerM3', label: '参考密度(t/m³)', kind: 'number', width: 120, min: 0.05, max: 30, step: 0.05 },
      { prop: 'enabled', label: '启用状态', kind: 'boolean', width: 95 },
    ],
    createEmptyRow: (n) => ({
      cargoCode: `CARGO_${String(n).padStart(2, '0')}`,
      nameZh: `新增货种 ${n}`,
      nameEn: `Cargo Type ${n}`,
      bizDomain: 'STEEL',
      defaultUnit: '吨',
      densityTonPerM3: 1.5,
      enabled: true,
    }),
  },
  'public.workstation.catalogjson': {
    key: 'public.workstation.catalogJson',
    title: '场站股道与作业工位目录 (public.workstation.catalogJson)',
    codeProp: 'stationCode',
    maxItems: 100,
    columns: [
      { prop: 'stationCode', label: '工位编码', kind: 'text', width: 150, required: true, placeholder: '如 TRACK-H5' },
      { prop: 'nameZh', label: '中文名称', kind: 'text', width: 180, required: true },
      { prop: 'areaCode', label: '区域编码', kind: 'text', width: 145, placeholder: 'REBAR_HANDOVER' },
      { prop: 'bizDomain', label: '业务域', kind: 'select', width: 110, required: true, options: ['STEEL', 'BULK', 'COMMON'] },
      { prop: 'trackNo', label: '股道/位置', kind: 'text', width: 95, placeholder: '货4' },
      { prop: 'allowedEquipmentPrefixes', label: '允许设备前缀(逗号分隔)', kind: 'csv', width: 165, placeholder: 'CR, BC' },
      { prop: 'enabled', label: '启用状态', kind: 'boolean', width: 95 },
    ],
    createEmptyRow: (n) => ({
      stationCode: `STATION-${String(n).padStart(2, '0')}`,
      nameZh: `新增作业工位 #${n}`,
      areaCode: 'GENERAL',
      bizDomain: 'COMMON',
      trackNo: '待定',
      allowedEquipmentPrefixes: ['CR'],
      enabled: true,
    }),
  },
  'public.equipment.typesjson': {
    key: 'public.equipment.typesJson',
    title: '接入设备品类标准 (public.equipment.typesJson)',
    codeProp: 'typeCode',
    maxItems: 100,
    columns: [
      { prop: 'typeCode', label: '品类编码', kind: 'text', width: 110, required: true, placeholder: '如 AGV' },
      { prop: 'nameZh', label: '中文名称', kind: 'text', width: 170, required: true },
      { prop: 'prefix', label: '设备前缀', kind: 'text', width: 105, placeholder: 'AGV-' },
      { prop: 'bizDomain', label: '业务域', kind: 'select', width: 110, required: true, options: ['STEEL', 'BULK', 'COMMON'] },
      { prop: 'glbTemplateKey', label: '三维 GLB 模板键', kind: 'text', width: 165, placeholder: 'gantry_crane_40t' },
      { prop: 'enabled', label: '启用状态', kind: 'boolean', width: 95 },
    ],
    createEmptyRow: (n) => ({
      typeCode: `EQ_${String(n).padStart(2, '0')}`,
      nameZh: `新增设备品类 #${n}`,
      prefix: `EQ${n}-`,
      bizDomain: 'COMMON',
      glbTemplateKey: 'generic_equipment',
      enabled: true,
    }),
  },
  'public.waitreason.catalogjson': {
    key: 'public.waitReason.catalogJson',
    title: '作业等待原因字典 (public.waitReason.catalogJson)',
    codeProp: 'reasonCode',
    maxItems: 100,
    columns: [
      { prop: 'reasonCode', label: '原因编码', kind: 'text', width: 180, required: true },
      { prop: 'nameZh', label: '中文描述', kind: 'text', width: 240, required: true },
      { prop: 'category', label: '分类', kind: 'select', width: 130, options: ['HANDOVER', 'STORAGE', 'EQUIPMENT', 'TRAFFIC', 'OTHER'] },
      { prop: 'enabled', label: '启用状态', kind: 'boolean', width: 95 },
    ],
    createEmptyRow: (n) => ({
      reasonCode: `WAIT_REASON_${String(n).padStart(2, '0')}`,
      nameZh: `新增等待原因 #${n}`,
      category: 'OTHER',
      enabled: true,
    }),
  },
  'wms.silo.zonesjson': {
    key: 'wms.silo.zonesJson',
    title: '散料筒仓分区与单仓容量 (wms.silo.zonesJson)',
    codeProp: 'zoneCode',
    maxItems: 32,
    columns: [
      { prop: 'zoneCode', label: '分区编码', kind: 'text', width: 145, required: true },
      { prop: 'nameZh', label: '分区名称', kind: 'text', width: 185, required: true },
      { prop: 'startSiloNo', label: '起始仓号', kind: 'number', width: 100, min: 1, max: 120, step: 1 },
      { prop: 'endSiloNo', label: '终止仓号', kind: 'number', width: 100, min: 1, max: 120, step: 1 },
      { prop: 'cargoCode', label: '适用货种', kind: 'text', width: 110, placeholder: 'FLY_ASH' },
      { prop: 'capacityTon', label: '单仓容量(吨)', kind: 'number', width: 120, min: 100, max: 20000, step: 100 },
      { prop: 'enabled', label: '启用状态', kind: 'boolean', width: 95 },
    ],
    createEmptyRow: (n) => ({
      zoneCode: `SILO-ZONE-${n}`,
      nameZh: `扩展筒仓区 #${n}`,
      startSiloNo: 41,
      endSiloNo: 44,
      cargoCode: 'FLY_ASH',
      capacityTon: 3000,
      enabled: true,
    }),
  },
  'video.camera.mappingsjson': {
    key: 'video.camera.mappingsJson',
    title: '监控摄像头中英文位置映射 (video.camera.mappingsJson)',
    codeProp: 'cameraCode',
    maxItems: 64,
    columns: [
      { prop: 'cameraCode', label: '机位编码', kind: 'text', width: 110, required: true, placeholder: 'CAM-09' },
      { prop: 'nameZh', label: '中文名称', kind: 'text', width: 175, required: true },
      { prop: 'nameEn', label: '英文名称', kind: 'text', width: 165 },
      { prop: 'areaCode', label: '区域', kind: 'select', width: 150, options: ['EAST_GATE', 'REBAR_HANDOVER', 'TIPPER_WORKZONE', 'SILO_LOADING', 'GENERAL'] },
      { prop: 'deviceCodes', label: '关联设备(逗号分隔)', kind: 'csv', width: 155, placeholder: 'CR-02, BC-07' },
      { prop: 'enabled', label: '启用状态', kind: 'boolean', width: 95 },
    ],
    createEmptyRow: (n) => ({
      cameraCode: `CAM-${String(n).padStart(2, '0')}`,
      nameZh: `扩展监控点位 #${String(n).padStart(2, '0')}（待标定）`,
      nameEn: `Extended Camera #${String(n).padStart(2, '0')}`,
      areaCode: 'GENERAL',
      deviceCodes: [],
      enabled: true,
    }),
  },
  'audit.trust.enabledeventtypesjson': {
    key: 'audit.trust.enabledEventTypesJson',
    title: 'TRUST 国密上链存证事件清单 (audit.trust.enabledEventTypesJson)',
    codeProp: 'eventType',
    maxItems: 100,
    columns: [
      { prop: 'eventType', label: '事件类型编码', kind: 'text', width: 215, required: true },
      { prop: 'nameZh', label: '中文说明', kind: 'text', width: 205, required: true },
      { prop: 'subsystemScope', label: '来源系统', kind: 'select', width: 110, options: ['SYS', 'PSMS', 'WMS', 'SCS', 'EHMS', 'DTS', 'ALL'] },
      { prop: 'requireReceipt', label: '校验链上回执', kind: 'boolean', width: 110 },
      { prop: 'enabled', label: '启用状态', kind: 'boolean', width: 95 },
    ],
    createEmptyRow: (n) => ({
      eventType: `CUSTOM_TRUST_EVENT_${n}`,
      nameZh: `自定义存证事件 #${n}`,
      subsystemScope: 'SYS',
      requireReceipt: true,
      enabled: true,
    }),
  },
}

export function getStructuredTableSchema(key: string): StructuredJsonTableSchema | null {
  return STRUCTURED_JSON_SCHEMAS[(key || '').trim().toLowerCase()] ?? null
}

export function isDtsLayerVisibilityKey(key: string): boolean {
  return (key || '').trim().toLowerCase() === 'dts.layer.defaultvisibilityjson'
}

export function parseDtsLayerVisibilityJson(raw: string): Record<string, boolean> {
  const base: Record<string, boolean> = { ...DEFAULT_DTS_LAYER_VISIBILITY }
  try {
    const parsed = JSON.parse(raw || '{}')
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      for (const [k, v] of Object.entries(parsed)) {
        if (typeof v === 'boolean') base[k] = v
      }
    }
  } catch {
    // keep default
  }
  return base
}

export function isVideoMappingsJsonKey(key: string): boolean {
  return (key || '').trim().toLowerCase() === 'video.camera.mappingsjson'
}

export function isExtendedJsonTextareaKey(key: string): boolean {
  const k = (key || '').trim().toLowerCase()
  return (
    k === 'video.camera.mappingsjson'
    || (k.endsWith('json') && (k.startsWith('video.') || k.startsWith('dts.') || k.startsWith('scs.') || k.startsWith('public.') || k.startsWith('wms.silo.') || k.startsWith('audit.trust.')))
  )
}

export function numberBoundsForConfig(item: Pick<SysConfigItem, 'key'>): NumberBounds {
  const key = (item.key || '').toLowerCase()
  if (key === 'video.camera.totalcount') return { min: 1, max: 64, precision: 0, step: 1 }
  if (key === 'video.record.segmentdurationsec') return { min: 60, max: 600, precision: 0, step: 30 }
  if (key === 'wms.silo.totalcount') return { min: 1, max: 120, precision: 0, step: 1 }
  if (key === 'wms.silo.highlevelalertpct' || key === 'wms.silo.lowlevelalertpct') return { min: 1, max: 99, precision: 0, step: 1 }
  if (key === 'wms.steel.maxstacklayers') return { min: 1, max: 12, precision: 0, step: 1 }
  if (key === 'psms.conflict.maxjudgelatencyms') return { min: 100, max: 60000, precision: 0, step: 100 }
  if (key === 'psms.conflict.minwindowgapmin') return { min: 1, max: 180, precision: 0, step: 1 }
  if (key === 'psms.workorder.receipttimeoutsec') return { min: 5, max: 300, precision: 0, step: 5 }
  if (key === 'ehms.health.warningscore' || key === 'ehms.health.criticalscore') return { min: 1, max: 100, precision: 0, step: 1 }
  if (key === 'ehms.inspection.defaultcycledays') return { min: 1, max: 365, precision: 0, step: 1 }
  if (key === 'scs.ai.confidencethreshold') return { min: 0.1, max: 0.99, precision: 2, step: 0.05 }
  if (key === 'scs.gantry.minwarningspacingm' || key === 'scs.gantry.minhardspacingm') return { min: 1, max: 100, precision: 1, step: 0.5 }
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

export function validateStructuredJsonText(
  key: string,
  raw: string,
): { ok: boolean; rows: Array<Record<string, unknown>>; error?: string } {
  const text = String(raw || '').trim()
  if (!text) return { ok: false, rows: [], error: 'JSON 内容不能为空' }
  if (text.length > 32000) return { ok: false, rows: [], error: 'JSON 长度不能超过 32000 字符' }
  if (/rtsp:\/\/|[a-z][a-z0-9+.-]*:\/\/[^\s/@]+:[^\s/@]+@/i.test(text)) {
    return { ok: false, rows: [], error: '安全规范禁止写入裸 rtsp:// 或携带账号密码的流地址' }
  }
  if (/"(?:password|passwd|apikey|secret|accesstoken)"|sk-/i.test(text)) {
    return { ok: false, rows: [], error: '安全规范禁止写入明文密码、密钥或令牌' }
  }
  let parsed: unknown
  try {
    parsed = JSON.parse(text)
  } catch (e) {
    return { ok: false, rows: [], error: `JSON 语法错误：${e instanceof Error ? e.message : String(e)}` }
  }
  const schema = getStructuredTableSchema(key)
  if (!schema) {
    if (Array.isArray(parsed)) return { ok: true, rows: parsed as Array<Record<string, unknown>> }
    if (parsed && typeof parsed === 'object') return { ok: true, rows: [] }
    return { ok: false, rows: [], error: '必须是合法的 JSON 数组或对象' }
  }
  if (!Array.isArray(parsed) || parsed.length === 0 || parsed.length > schema.maxItems) {
    return { ok: false, rows: [], error: `必须为包含 1~${schema.maxItems} 项的 JSON 数组` }
  }
  const seen = new Set<string>()
  const rows: Array<Record<string, unknown>> = []
  for (let i = 0; i < parsed.length; i++) {
    const it = parsed[i] as Record<string, unknown>
    if (!it || typeof it !== 'object' || Array.isArray(it)) {
      return { ok: false, rows: [], error: `第 ${i + 1} 项必须是 JSON 对象` }
    }
    const code = String(it[schema.codeProp] || '').trim()
    if (!/^[A-Za-z0-9_.-]{1,64}$/.test(code)) {
      return { ok: false, rows: [], error: `第 ${i + 1} 项 ${schema.codeProp} 格式无效` }
    }
    const up = code.toUpperCase()
    if (seen.has(up)) {
      return { ok: false, rows: [], error: `存在重复 ${schema.codeProp}：${up}` }
    }
    seen.add(up)
    const nameZh = String(it.nameZh || '').trim()
    if (!nameZh || nameZh.length > 128) {
      return { ok: false, rows: [], error: `条目 ${up} 必须提供非空 nameZh（≤128字）` }
    }
    if (key.toLowerCase() === 'wms.silo.zonesjson') {
      const sn = Number(it.startSiloNo)
      const en = Number(it.endSiloNo)
      if (!Number.isInteger(sn) || !Number.isInteger(en) || sn < 1 || en > 120 || sn > en) {
        return { ok: false, rows: [], error: `分区 ${up} 仓号范围须满足 1 <= startSiloNo <= endSiloNo <= 120` }
      }
    }
    rows.push({ ...it, enabled: it.enabled !== false })
  }
  return { ok: true, rows }
}

export function validateVideoCameraMappingsJsonText(raw: string): { ok: boolean; items: VideoCameraMappingItem[]; error?: string } {
  const check = validateStructuredJsonText('video.camera.mappingsJson', raw)
  if (!check.ok) return { ok: false, items: [], error: check.error }
  const items: VideoCameraMappingItem[] = check.rows.map((it) => ({
    cameraCode: String(it.cameraCode || '').trim().toUpperCase(),
    nameZh: String(it.nameZh || '').trim(),
    nameEn: String(it.nameEn || it.cameraCode || '').trim(),
    areaCode: String(it.areaCode || 'GENERAL').trim(),
    deviceCodes: Array.isArray(it.deviceCodes) ? it.deviceCodes.map((x) => String(x)) : [],
    enabled: it.enabled !== false,
    cadX: typeof it.cadX === 'number' ? it.cadX : undefined,
    cadY: typeof it.cadY === 'number' ? it.cadY : undefined,
    cadZ: typeof it.cadZ === 'number' ? it.cadZ : undefined,
  }))
  return { ok: true, items }
}

/** 根据摄像头总数自动补齐或保留既有映射清单（用于 SYS 页面一键演示 8→25 路扩展）。 */
export function syncCameraMappingsToTotalCount(rawJson: string, totalCount: number): string {
  const count = Math.max(1, Math.min(64, Math.floor(Number(totalCount) || 8)))
  let existing: VideoCameraMappingItem[] = []
  try {
    const parsed = JSON.parse(rawJson || '[]')
    if (Array.isArray(parsed)) existing = parsed as VideoCameraMappingItem[]
  } catch {
    existing = [...DEFAULT_VIDEO_CAMERA_MAPPINGS]
  }
  const byCode = new Map<string, VideoCameraMappingItem>()
  for (const item of existing) {
    if (item && item.cameraCode) byCode.set(String(item.cameraCode).trim().toUpperCase(), item)
  }
  const defaultsByCode = new Map(DEFAULT_VIDEO_CAMERA_MAPPINGS.map((d) => [d.cameraCode, d]))
  const out: VideoCameraMappingItem[] = []
  for (let i = 1; i <= count; i++) {
    const code = `CAM-${String(i).padStart(2, '0')}`
    const hit = byCode.get(code) || defaultsByCode.get(code)
    if (hit) {
      out.push({ ...hit, cameraCode: code })
    } else {
      out.push({
        cameraCode: code,
        nameZh: `扩展监控点位 #${String(i).padStart(2, '0')}（待标定）`,
        nameEn: `Extended Surveillance Camera #${String(i).padStart(2, '0')}`,
        areaCode: 'GENERAL',
        deviceCodes: [],
        enabled: true,
      })
    }
  }
  const outCodes = new Set(out.map((x) => x.cameraCode))
  for (const [k, v] of byCode.entries()) {
    if (!outCodes.has(k) && !/^CAM-\d{2}$/.test(k) && out.length < 64) {
      out.push(v)
    }
  }
  return JSON.stringify(out, null, 2)
}

/** 子系统专属可选附加提示词（如 ehms.ai.systemPrompt / wms.ai.systemPrompt / psms.ai.systemPrompt）允许留空。 */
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
  if (item.type === 'textarea') {
    if (isVideoMappingsJsonKey(item.key)) {
      const check = validateVideoCameraMappingsJsonText(value)
      if (!check.ok) return `「${item.label}」${check.error}`
    } else if (getStructuredTableSchema(item.key)) {
      const check = validateStructuredJsonText(item.key, value)
      if (!check.ok) return `「${item.label}」${check.error}`
    } else if (isDtsLayerVisibilityKey(item.key)) {
      try {
        const parsed = JSON.parse(value)
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
          return `「${item.label}」必须是合法 JSON 对象`
        }
        for (const [k, v] of Object.entries(parsed)) {
          if (typeof v !== 'boolean') return `「${item.label}」字段 ${k} 必须为布尔值`
        }
      } catch {
        return `「${item.label}」JSON 语法错误`
      }
    } else if (isExtendedJsonTextareaKey(item.key)) {
      if (value.length > 32000) return `「${item.label}」JSON 长度不能超过 32000 字符`
    } else if (value.length > 4000) {
      return `「${item.label}」长文本长度不能超过 4000 字符`
    }
  }
  if (item.type === 'string') {
    if (value.length > 500) return `「${item.label}」文本长度不能超过 500 字符`
    if ((item.key || '').toLowerCase() === 'video.record.namingpattern') {
      const p = value.trim()
      if (p.includes('..') || p.includes('/') || p.includes('\\')) {
        return `「${item.label}」禁止包含路径分隔符或 ..`
      }
      if (!p.includes('{cameraCode}') || !p.toLowerCase().endsWith('.mp4')) {
        return `「${item.label}」须包含 {cameraCode} 并以 .mp4 结尾`
      }
    }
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
  PUBLIC: [
    { key: 'public.cargo.typesJson', label: '全站货种标准目录 (JSON)', group: '公共目录(PUBLIC)', type: 'textarea', value: JSON.stringify(DEFAULT_PUBLIC_CARGO_TYPES), remark: 'B类公共目录（禁单子系统拆裂、禁物理删）；支撑 ★2.4.1 零改码新增货种' },
    { key: 'public.workstation.catalogJson', label: '场站股道与作业工位标准目录 (JSON)', group: '公共目录(PUBLIC)', type: 'textarea', value: JSON.stringify(DEFAULT_PUBLIC_WORKSTATIONS), remark: 'B类公共目录；统一场站股道与作业工位编码' },
    { key: 'public.equipment.typesJson', label: '接入设备品类与编码前缀标准 (JSON)', group: '公共目录(PUBLIC)', type: 'textarea', value: JSON.stringify(DEFAULT_PUBLIC_EQUIPMENT_TYPES), remark: 'B类公共目录；统一设备品类前缀与三维 GLB 模板键名' },
    { key: 'public.waitReason.catalogJson', label: '作业等待原因标准字典 (JSON)', group: '公共目录(PUBLIC)', type: 'textarea', value: JSON.stringify(DEFAULT_PUBLIC_WAIT_REASONS), remark: 'B类公共目录；对应规格书 3.7 ≥5 类等待原因统计口径' },
    { key: 'audit.trust.enabledEventTypesJson', label: 'TRUST 区块链国密存证事件清单 (JSON)', group: '公共目录(PUBLIC)', type: 'textarea', value: JSON.stringify(DEFAULT_AUDIT_TRUST_EVENTS), remark: 'B类公共目录；动态控制需提交 TRUST 国密存证的关键审计事件' },
  ],
  WMS: [
    { key: 'wms.steel.spanCount', label: '钢材跨数量（跨位数）', group: '仓储参数(WMS)', type: 'number', value: '13', unit: '跨', remark: '一期默认13跨（REBAR-BAY-01..13）；跨/库位主数据安全调整由WMS确认后执行' },
    { key: 'wms.steel.slotsPerSpan', label: '每跨标准库位数量', group: '仓储参数(WMS)', type: 'number', value: '10', unit: '个/跨', remark: '默认每跨10个存储位；有库存或流水的库位只停用不物理删除' },
    { key: 'wms.inventory.alertExpireDays', label: '物料超期存放告警阈值天数', group: '仓储参数(WMS)', type: 'number', value: '30', unit: '天', remark: '钢材及散料库存超期预警阈值' },
    { key: 'wms.silo.totalCount', label: '散料筒仓总座数（期望态）', group: '仓储参数(WMS)', type: 'number', value: '40', unit: '座', remark: 'C类两阶段落库（1~120座）；一期默认40座' },
    { key: 'wms.silo.zonesJson', label: '散料筒仓分区与单仓额定容量 (JSON)', group: '仓储参数(WMS)', type: 'textarea', value: JSON.stringify(DEFAULT_WMS_SILO_ZONES), remark: 'C类两阶段落库；定义水泥/粉煤灰筒仓号段与单仓容量' },
    { key: 'wms.silo.highLevelAlertPct', label: '筒仓高料位满仓阻断预警线', group: '仓储参数(WMS)', type: 'number', value: '85', unit: '%', remark: 'A类热生效（1~99%，须大于 lowLevelAlertPct）' },
    { key: 'wms.silo.lowLevelAlertPct', label: '筒仓低料位补料提醒线', group: '仓储参数(WMS)', type: 'number', value: '15', unit: '%', remark: 'A类热生效（1~99%，须小于 highLevelAlertPct）' },
    { key: 'wms.steel.maxStackLayers', label: '钢材单库位最大安全堆垛层数', group: '仓储参数(WMS)', type: 'number', value: '6', unit: '层', remark: 'A类热生效（1~12层）' },
    { key: 'wms.ai.systemPrompt', label: 'WMS 专属 AI 仓储智能体附加提示词（可选）', group: '仓储参数(WMS)', type: 'textarea', value: '', remark: 'A类热生效（0~4000字，可空）' },
  ],
  SCS: [
    { key: 'scs.alarm.pushMinLevel', label: 'SCS告警推送最低级别', group: '安全参数(SCS)', type: 'select', value: 'WARNING', options: ['INFO', 'WARNING', 'SERIOUS', 'CRITICAL'], remark: '已确认映射：INFO=提示(low)/WARNING=一般(medium)/SERIOUS=重要(high)/CRITICAL=紧急(critical)' },
    { key: 'scs.dts.pushMinLevel', label: '推送DTS三维弹窗最低告警级别', group: '安全参数(SCS)', type: 'select', value: 'WARNING', options: ['INFO', 'WARNING', 'SERIOUS', 'CRITICAL'], remark: '低于该级别只记录列表不触发三维大屏强制弹窗' },
    { key: 'scs.collision.distance.warningThresholdM', label: '防碰撞预警距离阈值', group: '安全参数(SCS)', type: 'number', value: '10.0', unit: '米', remark: '范围 0.5~100m，须满足 urgent < severe <= warning' },
    { key: 'scs.collision.distance.severeThresholdM', label: '防碰撞严重距离阈值', group: '安全参数(SCS)', type: 'number', value: '6.0', unit: '米', remark: '范围 0.5~100m，须满足 urgent < severe <= warning' },
    { key: 'scs.collision.distance.urgentThresholdM', label: '防碰撞紧急距离阈值', group: '安全参数(SCS)', type: 'number', value: '3.0', unit: '米', remark: '范围 0.5~100m，须满足 urgent < severe <= warning' },
    { key: 'scs.collision.distance.severeAlertThresholdM', label: '防碰撞严重告警触发距离', group: '安全参数(SCS)', type: 'number', value: '5.4', unit: '米', remark: '范围 0.5~50m（支持小数）' },
    { key: 'scs.personnel.position.ttlSeconds', label: '人员定位状态有效时长 TTL', group: '安全参数(SCS)', type: 'number', value: '30', unit: '秒', remark: '范围 5~300s，超期判定定位点位失效/离线' },
    { key: 'scs.ai.confidenceThreshold', label: 'SCS AI 视觉违章识别最低置信度', group: '安全参数(SCS)', type: 'number', value: '0.75', remark: 'A类热生效（0.10~0.99）' },
    { key: 'scs.gantry.minWarningSpacingM', label: '同轨门吊防撞预警间距阈值', group: '安全参数(SCS)', type: 'number', value: '15.0', unit: '米', remark: 'A类热生效（须大于 minHardSpacingM）' },
    { key: 'scs.gantry.minHardSpacingM', label: '同轨门吊防撞硬停机最小净距', group: '安全参数(SCS)', type: 'number', value: '6.0', unit: '米', remark: 'A类热生效（须小于 minWarningSpacingM）' },
  ],
  PSMS: [
    { key: 'psms.plan.defaultDispatchMode', label: '工艺任务默认派发模式', group: '工艺参数(PSMS)', type: 'select', value: 'AUTO_SPLIT', options: ['AUTO_SPLIT', 'MANUAL_CONFIRM'], remark: '默认工序分解派发方式（供 PSMS 后端按需拉取）' },
    { key: 'psms.conflict.maxJudgeLatencyMs', label: '共享资源冲突裁决最大时限', group: '工艺参数(PSMS)', type: 'number', value: '3000', unit: '毫秒', remark: 'A类热生效（100~60000ms）' },
    { key: 'psms.conflict.minWindowGapMin', label: '排程最小安全时间窗间隔', group: '工艺参数(PSMS)', type: 'number', value: '10', unit: '分钟', remark: 'A类热生效（1~180分钟）' },
    { key: 'psms.workorder.receiptTimeoutSec', label: '下发控制侧指令回执超时阈值', group: '工艺参数(PSMS)', type: 'number', value: '30', unit: '秒', remark: 'A类热生效（5~300秒）' },
    { key: 'psms.ai.systemPrompt', label: 'PSMS 专属 AI 工艺助手附加提示词（可选）', group: '工艺参数(PSMS)', type: 'textarea', value: '', remark: 'A类热生效（0~4000字，可空）' },
  ],
  EHMS: [
    { key: 'ehms.monitor.offlineThresholdSec', label: '设备离线判定超时时间', group: '设备参数(EHMS)', type: 'number', value: '45', unit: '秒', remark: '设备心跳超时阈值' },
    { key: 'ehms.ai.systemPrompt', label: 'EHMS 专属 AI 辅助分析提示词（可选附加指引）', group: '设备参数(EHMS)', type: 'textarea', value: '', remark: '0~4000字，默认空' },
    { key: 'ehms.health.warningScore', label: '设备健康评分黄灯预警线', group: '设备参数(EHMS)', type: 'number', value: '75', unit: '分', remark: 'A类热生效（须大于 criticalScore）' },
    { key: 'ehms.health.criticalScore', label: '设备健康评分红灯高危线', group: '设备参数(EHMS)', type: 'number', value: '50', unit: '分', remark: 'A类热生效（须小于 warningScore）' },
    { key: 'ehms.inspection.defaultCycleDays', label: '设备标准点检周期天数', group: '设备参数(EHMS)', type: 'number', value: '7', unit: '天', remark: 'A类热生效（1~365天）' },
  ],
  DTS: [
    { key: 'dts.realtime.pollIntervalMs', label: 'DTS只读数据轮询间隔', group: '孪生参数(DTS)', type: 'number', value: '5000', unit: '毫秒', remark: '现场局域网默认 5000ms' },
    { key: 'dts.render.qualityPreset', label: 'DTS 三维渲染画质档位', group: '孪生参数(DTS)', type: 'select', value: 'BALANCED', options: ['HIGH', 'BALANCED', 'PERFORMANCE'], remark: 'A类热生效；HIGH/BALANCED/PERFORMANCE' },
    { key: 'dts.layer.defaultVisibilityJson', label: 'DTS 默认图层显隐配置 (JSON)', group: '孪生参数(DTS)', type: 'textarea', value: JSON.stringify(DEFAULT_DTS_LAYER_VISIBILITY), remark: 'A类热生效；控制三维默认覆盖层显隐' },
  ],
  VIDEO: [
    { key: 'video.camera.totalCount', label: '监控摄像头总数（动态路数）', group: '视频监控参数(VIDEO)', type: 'number', value: '8', unit: '路', remark: '支持 1~64 路动态扩展' },
    { key: 'video.camera.mappingsJson', label: '摄像头点位中英文映射清单 (JSON)', group: '视频监控参数(VIDEO)', type: 'textarea', value: JSON.stringify(DEFAULT_VIDEO_CAMERA_MAPPINGS, null, 2), remark: 'JSON 数组（≤32000字，1~64路）' },
    { key: 'video.record.segmentDurationSec', label: '硬盘 MP4 录像切片周期', group: '视频监控参数(VIDEO)', type: 'number', value: '180', unit: '秒', remark: '范围 60~600 秒，推荐 180 秒' },
    { key: 'video.record.namingPattern', label: '硬盘 MP4 切片命名规范（东八区）', group: '视频监控参数(VIDEO)', type: 'string', value: '{cameraCode}_{startCST}_{endCST}.mp4', remark: '统一东八区 Asia/Shanghai(+08:00)' },
    { key: 'video.live.defaultGrid', label: '视频监控默认宫格数', group: '视频监控参数(VIDEO)', type: 'select', value: '8', options: ['1', '4', '8', '9', '16'], unit: '路', remark: '大屏默认8路同屏集中展示' },
    { key: 'video.live.profile', label: '宫格预览默认码流档位', group: '视频监控参数(VIDEO)', type: 'select', value: 'SUB', options: ['SUB', 'MAIN'], remark: '宫格统一用子码流(SUB)' },
    { key: 'video.stream.preferProtocol', label: '视频拉流首选协议', group: '视频监控参数(VIDEO)', type: 'select', value: 'WEBRTC', options: ['WEBRTC', 'HTTP_FLV', 'HLS'], remark: '低延时首选WebRTC' },
    { key: 'video.stream.subBitrateMbps', label: '子码流建议码率(中等清晰度)', group: '视频监控参数(VIDEO)', type: 'number', value: '2', unit: 'Mbps', remark: '推荐720p H.264 1.5~2Mbps' },
    { key: 'video.stream.mainBitrateMbps', label: '主码流建议码率(事件增强)', group: '视频监控参数(VIDEO)', type: 'number', value: '4', unit: 'Mbps', remark: '推荐1080p H.264 3~4Mbps' },
    { key: 'video.stream.gopSec', label: '关键帧间隔 GOP 上限', group: '视频监控参数(VIDEO)', type: 'number', value: '2', unit: '秒', remark: 'GOP<=2s' },
    { key: 'video.record.mode', label: '录像策略模式', group: '视频监控参数(VIDEO)', type: 'select', value: 'SUB_CONT_MAIN_EVENT', options: ['SUB_CONT_MAIN_EVENT', 'SUB_CONT_ONLY', 'MAIN_CONT_ONLY'], remark: '默认子码流连续+事件主码流增强' },
    { key: 'video.record.retentionDays', label: '录像建议留存天数', group: '视频监控参数(VIDEO)', type: 'number', value: '15', unit: '天', remark: '默认15天' },
    { key: 'video.record.preEventSec', label: '事件前录像回溯窗口', group: '视频监控参数(VIDEO)', type: 'number', value: '15', unit: '秒', remark: '事件前15秒' },
    { key: 'video.record.postEventSec', label: '事件后录像持续窗口', group: '视频监控参数(VIDEO)', type: 'number', value: '30', unit: '秒', remark: '事件后30秒' },
  ],
  AI: [
    { key: 'ai.llm.baseUrl', label: '本地AI大模型推理服务地址', group: '大模型参数(AI)', type: 'string', value: 'http://llm.bpoc.internal:8000/v1', remark: '非密占位地址' },
    { key: 'ai.llm.model', label: '本地AI大模型模型标识', group: '大模型参数(AI)', type: 'string', value: 'qwen-local', remark: '模型名称/别名' },
    { key: 'ai.llm.temperature', label: '大模型采样温度 temperature', group: '大模型参数(AI)', type: 'number', value: '0.2', remark: '范围 0.0~2.0' },
    { key: 'ai.llm.maxTokens', label: '大模型最大输出 Token 数', group: '大模型参数(AI)', type: 'number', value: '1000', unit: 'tokens', remark: '建议 256~8192' },
    { key: 'ai.llm.timeoutMs', label: '大模型调用超时时间', group: '大模型参数(AI)', type: 'number', value: '60000', unit: '毫秒', remark: '超时须大于实测推理时间' },
    { key: 'ai.llm.apiKeyRef', label: '大模型密钥引用名（不存密钥本体）', group: '大模型参数(AI)', type: 'string', value: 'ENV_AI_API_KEY', remark: '仅写环境变量名或K8s Secret键名' },
    { key: 'ai.llm.systemPrompt', label: 'AI辅助分析系统提示词模板', group: '大模型参数(AI)', type: 'textarea', value: '你是铁路货运装卸作业辅助分析助手。仅依据系统提供的结构化数据作答，结论须注明依据的数据项；输出须包含候选原因、检查建议与置信说明，严禁直接生成或下发任何设备控制指令，最终结论由授权人员复核确认。', remark: '统一提示词模板真源' },
  ],
}

export function missingPresetsForTab(existingKeys: Set<string>, tab: ConfigTabValue): ConfigPresetTemplate[] {
  const all = Object.values(PRESET_TEMPLATES_BY_TAB).flat()
  const target = tab === 'ALL' ? all : (PRESET_TEMPLATES_BY_TAB[tab] || [])
  return target.filter((t) => !existingKeys.has(t.key))
}
