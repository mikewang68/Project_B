/**
 * TaskID 任务追溯与 DTS 三维回放深链工具（纯函数，无框架依赖，可单测）
 */
import type { TaskEventItem, TaskSummaryItem } from './types'

export function isValidTaskIdInput(raw: string): boolean {
  const v = (raw || '').trim()
  return /^[A-Za-z0-9_.:\-]{1,128}$/.test(v)
}

/**
 * 根据当前访问域名自动识别 DTS 入口源站：
 * - 公网隧道域名（*.bproject.de5.net）跳 https://dts.bproject.de5.net，避免公网下回跳内网域名；
 * - 其余内网域名沿用 https://dts.bpoc.internal。
 */
export function resolveDefaultDtsOrigin(): string {
  if (typeof window !== 'undefined' && window.location && window.location.hostname) {
    const host = window.location.hostname.toLowerCase()
    if (host === 'bproject.de5.net' || host.endsWith('.bproject.de5.net')) {
      return 'https://dts.bproject.de5.net'
    }
  }
  return 'https://dts.bpoc.internal'
}

function sanitizeReturnUrl(raw?: string): string {
  const val = (raw || '').trim()
  if (!val) return ''
  if (val.startsWith('/') && !val.startsWith('//')) return val
  try {
    const u = new URL(val)
    if (u.protocol === 'https:' || u.protocol === 'http:') return u.toString()
  } catch {
    return ''
  }
  return ''
}

/**
 * 构建跳转 DTS 三维回放的统一 SSO 免登地址（严格单窗切换，携带 returnUrl 返回原系统）：
 * 走 <dtsOrigin>/sso/start?page=DTS:home&next=/dts/?taskId=...&replay=1&projectId=...
 * 遵循 cross_domain_sso.py deep_link_next 安全约束（同源相对路径、禁止 token/ticket/password/session 参数）。
 */
export function buildDtsReplaySsoUrl(
  taskId: string,
  projectId?: string,
  dtsOrigin?: string,
  returnUrl?: string,
): string {
  const nextParams = new URLSearchParams()
  nextParams.set('taskId', taskId.trim())
  nextParams.set('replay', '1')
  nextParams.set('systemCode', 'SYS')
  if (projectId && projectId.trim()) nextParams.set('projectId', projectId.trim())
  const safeRet = sanitizeReturnUrl(returnUrl)
  if (safeRet) nextParams.set('returnUrl', safeRet)
  const next = `/dts/?${nextParams.toString()}`

  const params = new URLSearchParams()
  params.set('page', 'DTS:home')
  params.set('next', next)
  const origin = (dtsOrigin || resolveDefaultDtsOrigin()).replace(/\/+$/, '')
  return `${origin}/sso/start?${params.toString()}`
}

/**
 * 构建跳转 DTS 按时间点提取 MP4 视频切片的统一 SSO 免登地址（严格单窗切换，携带 returnUrl）。
 */
export function buildDtsVideoClipSsoUrl(opts: {
  targetTime: string
  taskId?: string
  deviceCode?: string
  areaCode?: string
  projectId?: string
  regionId?: string
  dtsOrigin?: string
  returnUrl?: string
}): string {
  const nextParams = new URLSearchParams()
  nextParams.set('mode', 'playback')
  nextParams.set('systemCode', 'SYS')
  nextParams.set('targetTime', (opts.targetTime || new Date().toISOString()).trim())
  if (opts.taskId && opts.taskId.trim()) nextParams.set('taskId', opts.taskId.trim())
  if (opts.deviceCode && opts.deviceCode.trim()) nextParams.set('deviceCode', opts.deviceCode.trim())
  if (opts.areaCode && opts.areaCode.trim()) nextParams.set('areaCode', opts.areaCode.trim())
  if (opts.projectId && opts.projectId.trim()) nextParams.set('projectId', opts.projectId.trim())
  if (opts.regionId && opts.regionId.trim()) nextParams.set('regionId', opts.regionId.trim())
  const safeRet = sanitizeReturnUrl(opts.returnUrl)
  if (safeRet) nextParams.set('returnUrl', safeRet)
  const next = `/dts/video-wall?${nextParams.toString()}`

  const params = new URLSearchParams()
  params.set('page', 'DTS:home')
  params.set('next', next)
  const origin = (opts.dtsOrigin || resolveDefaultDtsOrigin()).replace(/\/+$/, '')
  return `${origin}/sso/start?${params.toString()}`
}

export interface TimelineStageGroup {
  key: string
  title: string
  subsystemCode: string
  items: TaskEventItem[]
}

export function groupTimelineByStage(items: TaskEventItem[]): TimelineStageGroup[] {
  const groups: TimelineStageGroup[] = []
  let cur: TimelineStageGroup | null = null
  for (const it of items || []) {
    const sub = it.subsystemCode || 'UNKNOWN'
    if (!cur || cur.subsystemCode !== sub) {
      cur = { key: `${sub}-${groups.length}`, title: `${sub} · 业务操作`, subsystemCode: sub, items: [] }
      groups.push(cur)
    }
    cur.items.push(it)
  }
  return groups
}

export function hasExceptionStep(items: Array<Pick<TaskEventItem, 'statusCode' | 'actionType'>>): boolean {
  return (items || []).some((x) => x.statusCode === 'EXCEPTION' || x.actionType === 'EXCEPTION')
}

export function summarizeStepTagType(it: Pick<TaskEventItem, 'statusCode' | 'actionType'>): 'success' | 'danger' | 'info' | 'warning' | 'primary' {
  if (it.statusCode === 'EXCEPTION' || it.actionType === 'EXCEPTION') return 'danger'
  if (it.actionType === 'CLICK') return 'info'
  if (it.actionType === 'AUTH') return 'primary'
  return 'success'
}

export function computeTotalDurationMs(items: Array<Pick<TaskEventItem, 'eventTime'>>): number {
  if (!items || items.length === 0) return 0
  const first = new Date(items[0].eventTime).getTime()
  const last = new Date(items[items.length - 1].eventTime).getTime()
  if (!Number.isFinite(first) || !Number.isFinite(last) || last < first) return 0
  return last - first
}

export function actionTypeLabel(t: string): string {
  switch (t) {
    case 'BIZ_STEP': return '业务步骤'
    case 'CLICK': return '界面点击'
    case 'EXCEPTION': return '异常告警'
    case 'AUTH': return '权限认证'
    default: return t || '-'
  }
}

export type { TaskEventItem, TaskSummaryItem }
