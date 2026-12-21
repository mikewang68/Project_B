import type { FencePoint, FenceRecord } from './fence'
import type { EquipmentPoint, PersonnelPoint } from './overview'

export interface MapLocationContext {
  /** 当前告警精确关联且可见的生效围栏。 */
  fence?: FenceRecord
  /** 当前告警精确关联且可见的人员。 */
  people: PersonnelPoint[]
  /** 当前告警精确关联且可见的设备。 */
  equipment: EquipmentPoint[]
  /** 当前位于关联围栏内部、边界或已配置隔离带内的其他人员。 */
  nearby: PersonnelPoint[]
}

/** key 标识一次主动定位，刷新数据不触发重复聚焦。 */
export interface MapLocation {
  key: string
  label: string
  kind?: 'track' | 'points' | 'area'
  points: FencePoint[]
  /** 当前对象上下文，与 points 中的历史记录点分层展示。 */
  context?: MapLocationContext
}

export const layerNames = {
  people: '人员', equipment: '设备', collision: '防碰撞连线', fences: '电子围栏', railTracks: '铁路股道侵限带', risks: 'CAD 风险参考', labels: '建筑名称', track: '人员轨迹', minimap: '鹰眼小地图',
} as const
export type MapLayer = keyof typeof layerNames
export type MapLayers = Record<MapLayer, boolean>
