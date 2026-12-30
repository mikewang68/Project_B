import type { AlertEvent, AlertStatus, LinkageStepState } from '@/types/alert'
import { mapAlertEvent } from './alert'
import { alertPhotoUrl } from '@/api/http'
import type { IncidentSource, IncidentStatus, MobileIncident } from '@/types/incident'
import { formatEventMinute, formatEventTime } from '@/utils/eventTime'

/**
 * Alert（权威源）→ 移动端 / 大屏 ViewModel 适配层。
 * 三端共享同一 alertId；移动端六态由 Alert 主状态 + mobileStage 投影得到。
 * 没有人员实时位置来源，因此不提供“距你多远”；地图只使用告警证据或精确匹配的地图对象。
 */

const INCIDENT_SOURCES: IncidentSource[] = ['人员安全', '设备防碰撞', 'AI违规', '设备异常', '系统异常', '现场上报']

/** 主状态 + 现场阶段 → 移动端展示状态 */
export function mapMobileStatus(alertStatus: AlertStatus, mobileStage?: string | null): IncidentStatus {
  switch (alertStatus) {
    case '已关闭':
      return '已关闭'
    case '待复核':
      return '待复核'
    case '处理中':
      return '处理中'
    case '待处理':
      if (mobileStage === 'ACCEPTED') return '已接单'
      if (mobileStage === 'ARRIVED') return '已到场'
      return '待接单'
    case '已升级':
      return mobileStage === 'ACCEPTED' ? '已接单' : mobileStage === 'ARRIVED' ? '已到场' : '处理中'
    default:
      // 待确认 / 待派单 / 已确认：尚未派发现场，列表层会过滤，这里给待接单占位
      return '待接单'
  }
}

/** 已派发到现场的告警；待确认 / 待派单属于管理端流程，不计入移动端的待办。 */
export function isDispatched(incident: Pick<MobileIncident, 'alertStatus'>): boolean {
  return !['待确认', '待派单', '已确认'].includes(incident.alertStatus)
}

/** 大屏展示用状态：尚未派发的告警显示管理端真实状态，不能写成“待接单”。 */
export function screenStatus(incident: Pick<MobileIncident, 'alertStatus' | 'status'>): string {
  return isDispatched(incident) ? incident.status : incident.alertStatus
}

/** 告警对象是人员时取出人员编号，例如「赵磊（P-1003）」里的 P-1003；设备等其他对象返回空。 */
export function targetPersonId(target: string): string {
  return /（(P-[^（）]+)）/i.exec(target)?.[1]?.toUpperCase() ?? ''
}

function hmm(isoOrHms?: string | null): string | undefined {
  if (!isoOrHms) return undefined
  // 已是 HH:mm:ss 直接截成 HH:mm
  const match = /(\d{2}:\d{2})(:\d{2})?/.exec(isoOrHms)
  return match ? match[1] : undefined
}

type MobileLinkage = MobileIncident['linkage']

function stepStateToTone(state: LinkageStepState | undefined): NonNullable<MobileLinkage>['soundLight'] {
  if (state === 'success') return 'done'
  if (state === 'running') return 'running'
  if (state === 'failed') return 'failed'
  return 'idle'
}

function mapLinkage(alert: AlertEvent): MobileLinkage {
  if (!alert.linkageAvailable && alert.linkage.length === 0) return undefined
  const byId = new Map(alert.linkage.map((s) => [s.id, s.state]))
  const requested = alert.linkage.some((s) => s.state !== 'wait')
  return {
    soundLight: stepStateToTone(byId.get('sound-light')),
    ...(alert.soundLightOnly ? {
      soundLightOnly: true,
      soundLightDetail: alert.linkage.find((step) => step.id === 'sound-light')?.detail,
      takeover: alert.takeover,
    } : {}),
    shutdown: stepStateToTone(byId.get('shutdown')),
    plc: stepStateToTone(byId.get('plc')),
    requested,
  }
}

/** 一句话联动状态：只写已经收到的回执，没有触发就直说没有触发。 */
export function linkageSummary(linkage: MobileLinkage): string {
  if (!linkage) return '该事件没有联动'
  if (!linkage.requested) return '尚未触发联动'
  if (linkage.takeover) return '已记录人工现场确认'
  if ([linkage.soundLight, linkage.shutdown, linkage.plc].includes('failed')) return '联动异常，需人工现场确认'
  if (linkage.soundLightOnly && linkage.soundLightDetail) return linkage.soundLightDetail
  const soundLight = linkage.soundLight === 'done' ? '现场声光已触发'
    : linkage.soundLight === 'running' ? '声光示警执行中' : '等待声光回执'
  if (linkage.plc === 'done') return `${soundLight} · 已收到设备侧回执`
  return linkage.plc === 'running' ? `${soundLight} · 等待设备侧回执` : soundLight
}

const FALLBACK_EVIDENCE: MobileIncident['evidence'] = {
  kind: 'system-metric',
  metrics: [],
  description: '事件证据加载中',
}

/** AlertEvent → MobileIncident（单条投影） */
export function mapAlertToMobileIncident(input: AlertEvent | unknown): MobileIncident {
  const alert = mapAlertEvent(input)
  const mobileStatus = mapMobileStatus(alert.status, alert.mobileStage)
  const treatment = alert.treatment
  const evidence = alert.evidence
  const evidencePhotos = evidence?.kind === 'system-metric' ? evidence.photos ?? [] : []
  const photos = [...evidencePhotos, ...(treatment?.photos ?? [])].map(photo => ({ id: photo.id, name: photo.name,
    thumb: alertPhotoUrl(alert.id, photo.id), time: formatEventTime(photo.uploadedAt, photo.uploadedAt), uploadedBy: photo.uploadedBy }))
  const source = (INCIDENT_SOURCES as string[]).includes(alert.source)
    ? (alert.source as IncidentSource)
    : '系统异常'

  return {
    id: alert.id,
    title: alert.title,
    risk: alert.risk,
    source,
    area: alert.area,
    target: alert.target,
    time: formatEventMinute(alert.occurredAt, hmm(alert.time) ?? alert.time),
    status: mobileStatus,
    alertStatus: alert.status,
    mobileStage: alert.mobileStage,
    dedupKey: alert.dedupKey,
    decisionSourceType: alert.decisionSourceType,
    decisionSourceCode: alert.decisionSourceCode,
    evidence: alert.evidence ?? FALLBACK_EVIDENCE,
    timeline: alert.timeline,
    assignee: alert.assignee,
    acceptTime: formatEventMinute(alert.acceptedAt) || hmm(alert.acceptTime),
    arriveTime: formatEventMinute(alert.arrivedAt) || undefined,
    handleTime: hmm(alert.acceptTime),
    submitTime: formatEventMinute(treatment?.submittedAt) || hmm(treatment?.submitTime),
    measures: treatment?.measures ?? [],
    siteNote: treatment?.result ?? '',
    riskCleared: treatment ? treatment.result?.includes('解除') ?? false : null,
    photos,
    note: treatment?.note ?? '',
    upgradedFrom: alert.upgradedFrom,
    occurredAt: alert.occurredAt,
    linkage: mapLinkage(alert),
  }
}

export function mapAlertsToMobileIncidents(list: unknown[]): MobileIncident[] {
  return list.map(mapAlertToMobileIncident)
}
