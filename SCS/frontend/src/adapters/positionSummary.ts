import type { PersonnelPoint } from '@/types/overview'
import type { FenceRecord } from '@/types/fence'
import { isMapPoint } from './overview'
import { nearestHazard, usablePosition } from './mapSafety'

const reportFormat = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false,
})

export function positionLabel(person: PersonnelPoint, available = true) {
  if (!available) return '刷新失败'
  if (person.status === '离线' || person.state === 'offline' || person.braceletStatus === '离线') return '离线'
  if (!isMapPoint(person)) return '坐标无效'
  if (person.positioningQuality?.trim() === '无信号' || person.braceletStatus === '无信号') return '无信号'
  if (person.positionSource === 'expired') return '上报已过期'
  if (person.status !== '在线') return '在线状态未知'
  if (!usablePosition(person)) return '来源待核实'
  if (person.positionSource === 'snapshot') return '台账位置'
  return Number.isFinite(Date.parse(person.reportedAt ?? '')) ? '实时上报' : '来源待核实'
}

export function positionSummary(person: PersonnelPoint, fences: FenceRecord[], available = true) {
  const at = Date.parse(person.reportedAt ?? '')
  const received = Number.isFinite(at) ? reportFormat.format(at) : ''
  const quality = person.positioningQuality?.trim() || '未提供'
  const source = positionLabel(person, available)
  const usable = source === '实时上报' || source === '台账位置'
  const distance = usable ? nearestHazard(person, fences) : undefined
  const relation = distance && { inside: '围栏内', boundary: '边界上', buffer: '隔离带内', outside: '围栏外' }[distance.relation]
  const metres = distance && (distance.metres > 0 && distance.metres < 0.1 ? '不足 0.1 米' : `${distance.metres.toFixed(1)} 米`)
  const reading = distance ? `${relation} · 距边界 ${metres}` : usable ? '无可用的生效危险围栏' : '暂不计算距离'
  const caution = !usable || quality === '较低' || person.positionSource !== 'live'
  return { person, source, received, quality, distance, reading, caution }
}

export type PositionSummary = ReturnType<typeof positionSummary>
