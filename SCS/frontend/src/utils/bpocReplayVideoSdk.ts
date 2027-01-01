/**
 * Project B 跨系统公共函数 SDK（纯 TS 零框架依赖，对齐雷文 50785922 DTS/apps/admin/src/sdk/bpocReplayVideoSdk.ts）。
 *
 * 对齐第 27 次组会纪要与联合对接要点：
 * 1. openTaskReplay：按 TaskID 打开操作日志纯动画三维复现（严守不动业务库、不碰真实设备红线）；
 * 2. openVideoClipByTime：按时间点提取硬盘 MP4 监控片段（仅传 deviceCode/areaCode 时自动反查就近 cameraCode）；
 * 3. 严守单窗口切换规范：mode 仅支持 'same-tab'（默认，当前窗口切换并带回跳按钮）或 'modal-iframe'（页内模态框内嵌 ?embed=1，支持 ESC 关闭清理），
 *    绝不使用 window.open / _blank 新开浏览器窗口，绝不使用 v-html / innerHTML。
 */

export type BpocSystemCode = 'PSMS' | 'WMS' | 'SCS' | 'EHMS' | 'DTS' | 'SYS' | string
export type BpocOpenMode = 'same-tab' | 'modal-iframe'

export interface OpenTaskReplayParams {
  taskId: string
  systemCode: BpocSystemCode
  projectId?: string | undefined
  regionId?: string | undefined
  focusTime?: string | undefined
  mode?: BpocOpenMode | undefined
  returnUrl?: string | undefined
  dtsOrigin?: string | undefined
}

export interface OpenVideoClipParams {
  systemCode: BpocSystemCode
  targetTime: string
  cameraCode?: string | undefined
  deviceCode?: string | undefined
  areaCode?: string | undefined
  taskId?: string | undefined
  projectId?: string | undefined
  regionId?: string | undefined
  preSec?: number | undefined
  postSec?: number | undefined
  mode?: BpocOpenMode | undefined
  returnUrl?: string | undefined
  dtsOrigin?: string | undefined
  scsOrigin?: string | undefined
  fetchImpl?: typeof fetch | undefined
}

function hasControlChars(raw: string): boolean {
  for (let i = 0; i < raw.length; i += 1) {
    const code = raw.charCodeAt(i)
    if (code <= 0x1f || code === 0x7f) return true
  }
  return false
}

function isTrustedBpocUrl(u: URL): boolean {
  if (u.username || u.password) return false
  const host = u.hostname.toLowerCase()
  if (!host || host.endsWith('.')) return false
  const isLoopback = host === 'localhost' || host === '127.0.0.1' || host === '::1' || host === '[::1]'
  const protocolAllowed = u.protocol === 'https:' || (u.protocol === 'http:' && isLoopback)
  if (!protocolAllowed) return false
  const sameOrigin = typeof window !== 'undefined' && !!window.location?.origin && u.origin === window.location.origin
  const trustedHost = host === 'bproject.de5.net'
    || host.endsWith('.bproject.de5.net')
    || host === 'bpoc.internal'
    || host.endsWith('.bpoc.internal')
  return sameOrigin || trustedHost || isLoopback
}

/** 净化并校验证书/域名受信来源（仅允许当前同源、*.bproject.de5.net、*.bpoc.internal 或本地回环）。 */
export function sanitizeTrustedBpocOrigin(raw: string | undefined, fallback: string): string {
  const val = (raw || '').trim()
  if (!val || hasControlChars(val)) return fallback
  try {
    const u = new URL(val)
    if (!isTrustedBpocUrl(u)) return fallback
    return u.origin.replace(/\/+$/, '')
  } catch {
    return fallback
  }
}

export function resolveDefaultDtsOrigin(): string {
  if (typeof window !== 'undefined' && window.location?.hostname) {
    const host = window.location.hostname.toLowerCase()
    if (host === 'dts.bpoc.internal') {
      return sanitizeTrustedBpocOrigin(window.location.origin, 'https://dts.bpoc.internal')
    }
    if (host === 'dts.bproject.de5.net') {
      return sanitizeTrustedBpocOrigin(window.location.origin, 'https://dts.bproject.de5.net')
    }
    if (host === 'bproject.de5.net' || host.endsWith('.bproject.de5.net')) {
      return 'https://dts.bproject.de5.net'
    }
  }
  return 'https://dts.bpoc.internal'
}

export function sanitizeSafeReturnUrl(raw?: string): string {
  const val = (raw || '').trim()
  if (!val || hasControlChars(val)) return ''
  if (val.startsWith('/')) {
    if (val.startsWith('//') || val.includes('\\')) return ''
    return val
  }
  try {
    const u = new URL(val)
    return isTrustedBpocUrl(u) ? u.toString() : ''
  } catch {
    return ''
  }
}

export function isSafeEmbedUrl(raw: string): boolean {
  const val = raw.trim()
  if (!val || hasControlChars(val)) return false
  if (val.startsWith('/')) {
    return !val.startsWith('//') && !val.includes('\\')
  }
  try {
    const u = new URL(val)
    return isTrustedBpocUrl(u)
  } catch {
    return false
  }
}

function currentPageUrl(): string {
  if (typeof window !== 'undefined' && window.location?.href) {
    return window.location.href
  }
  return ''
}

function buildSsoBridgeUrl(origin: string, nextPath: string): string {
  const cleanOrigin = origin.replace(/\/+$/, '')
  // 若已经在 DTS 同源页面下，直接返回同源相对/绝对地址，无需多跳一次 /sso/start
  if (typeof window !== 'undefined' && window.location?.origin === cleanOrigin) {
    return `${cleanOrigin}${nextPath}`
  }
  const qs = new URLSearchParams()
  qs.set('page', 'DTS:home')
  qs.set('next', nextPath)
  return `${cleanOrigin}/sso/start?${qs.toString()}`
}

/** 构造操作日志纯动画复现独立页 URL（纯函数，可用于 SSR / 单测 / 按钮 href）。 */
export function buildTaskReplayUrl(params: OpenTaskReplayParams): string {
  const taskId = String(params.taskId || '').trim()
  if (!taskId) {
    throw new Error('openTaskReplay 必须提供非空 taskId')
  }
  const origin = sanitizeTrustedBpocOrigin(params.dtsOrigin, resolveDefaultDtsOrigin())
  const mode: BpocOpenMode = params.mode === 'modal-iframe' ? 'modal-iframe' : 'same-tab'
  const nextQs = new URLSearchParams()
  nextQs.set('replay', '1')
  nextQs.set('taskId', taskId)
  nextQs.set('systemCode', String(params.systemCode || 'DTS').trim().toUpperCase())
  if (params.projectId?.trim()) nextQs.set('projectId', params.projectId.trim())
  if (params.regionId?.trim()) nextQs.set('regionId', params.regionId.trim())
  if (params.focusTime?.trim()) nextQs.set('focusTime', params.focusTime.trim())
  if (mode === 'modal-iframe') {
    nextQs.set('embed', '1')
  } else {
    const ret = sanitizeSafeReturnUrl(params.returnUrl ?? currentPageUrl())
    if (ret) nextQs.set('returnUrl', ret)
  }
  return buildSsoBridgeUrl(origin, `/dts/?${nextQs.toString()}`)
}

interface CameraLookupItem {
  cameraCode?: string
  cameraId?: string
}

interface CameraLookupBody {
  cameras?: CameraLookupItem[]
  items?: CameraLookupItem[]
  data?: CameraLookupItem[] | { cameras?: CameraLookupItem[]; items?: CameraLookupItem[] }
}

function extractCameraList(body: CameraLookupBody | null): CameraLookupItem[] {
  if (!body || typeof body !== 'object') return []
  if (Array.isArray(body.cameras)) return body.cameras
  if (Array.isArray(body.items)) return body.items
  if (Array.isArray(body.data)) return body.data
  if (body.data && typeof body.data === 'object') {
    if (Array.isArray(body.data.cameras)) return body.data.cameras
    if (Array.isArray(body.data.items)) return body.data.items
  }
  return []
}

/** 当调用方只提供 deviceCode / areaCode 时，按优先级只读反查就近 cameraCode（先查 DTS/SCS 公共点位接口，失败返回空串由回放页自动再查）。 */
export async function resolveCameraCodeByDeviceOrArea(params: {
  systemCode: BpocSystemCode
  deviceCode?: string | undefined
  areaCode?: string | undefined
  projectId?: string | undefined
  regionId?: string | undefined
  dtsOrigin?: string | undefined
  scsOrigin?: string | undefined
  fetchImpl?: typeof fetch | undefined
}): Promise<string> {
  const dev = (params.deviceCode || '').trim()
  const area = (params.areaCode || '').trim()
  if (!dev && !area) return ''
  const fetchFn = params.fetchImpl ?? (typeof fetch !== 'undefined' ? fetch : undefined)
  if (!fetchFn) return ''

  const qs = new URLSearchParams()
  qs.set('systemCode', String(params.systemCode || 'DTS').trim().toUpperCase())
  if (dev) qs.set('deviceCode', dev)
  if (area) qs.set('areaCode', area)
  if (params.projectId?.trim()) qs.set('projectId', params.projectId.trim())
  if (params.regionId?.trim()) qs.set('regionId', params.regionId.trim())

  const candidates: string[] = []
  const dtsOrigin = sanitizeTrustedBpocOrigin(params.dtsOrigin, resolveDefaultDtsOrigin())
  candidates.push(`${dtsOrigin}/api/v1/dts/video/cameras?${qs.toString()}`)
  const safeScsOrigin = sanitizeTrustedBpocOrigin(params.scsOrigin, '')
  if (safeScsOrigin) {
    candidates.push(`${safeScsOrigin}/api/v1/video/cameras?${qs.toString()}`)
  }

  for (const url of candidates) {
    try {
      const resp = await fetchFn(url, {
        method: 'GET',
        credentials: 'include',
        headers: { Accept: 'application/json' },
      })
      if (!resp.ok) continue
      const body = (await resp.json().catch(() => null)) as CameraLookupBody | null
      const list = extractCameraList(body)
      const first = list.find((c) => c && (c.cameraCode || c.cameraId))
      const code = String(first?.cameraCode || first?.cameraId || '').trim().toUpperCase()
      if (code) return code
    } catch {
      // 忽略跨域/网络失败，由目标页自动反查兜底
    }
  }
  return ''
}

/** 构造按时间点提取硬盘 MP4 片段回放页 URL（纯函数）。 */
export function buildVideoClipUrl(params: OpenVideoClipParams & { resolvedCameraCode?: string | undefined }): string {
  const targetTime = String(params.targetTime || '').trim()
  if (!targetTime) {
    throw new Error('openVideoClipByTime 必须提供非空 targetTime（ISO-8601 +08:00）')
  }
  const origin = sanitizeTrustedBpocOrigin(params.dtsOrigin, resolveDefaultDtsOrigin())
  const mode: BpocOpenMode = params.mode === 'modal-iframe' ? 'modal-iframe' : 'same-tab'
  const cam = (params.resolvedCameraCode || params.cameraCode || '').trim().toUpperCase()

  const nextQs = new URLSearchParams()
  nextQs.set('mode', 'playback')
  nextQs.set('systemCode', String(params.systemCode || 'DTS').trim().toUpperCase())
  nextQs.set('targetTime', targetTime)
  if (cam) nextQs.set('cameraCodes', cam)
  if (params.deviceCode?.trim()) nextQs.set('deviceCode', params.deviceCode.trim())
  if (params.areaCode?.trim()) nextQs.set('areaCode', params.areaCode.trim())
  if (params.taskId?.trim()) nextQs.set('taskId', params.taskId.trim())
  if (params.projectId?.trim()) nextQs.set('projectId', params.projectId.trim())
  if (params.regionId?.trim()) nextQs.set('regionId', params.regionId.trim())
  if (typeof params.preSec === 'number' && Number.isFinite(params.preSec)) {
    nextQs.set('preSec', String(Math.max(0, Math.floor(params.preSec))))
  }
  if (typeof params.postSec === 'number' && Number.isFinite(params.postSec)) {
    nextQs.set('postSec', String(Math.max(0, Math.floor(params.postSec))))
  }
  if (mode === 'modal-iframe') {
    nextQs.set('embed', '1')
  } else {
    const ret = sanitizeSafeReturnUrl(params.returnUrl ?? currentPageUrl())
    if (ret) nextQs.set('returnUrl', ret)
  }
  return buildSsoBridgeUrl(origin, `/dts/video-wall?${nextQs.toString()}`)
}

const MODAL_CONTAINER_ID = '__bpoc_replay_video_modal__'
let activeKeydownHandler: ((evt: KeyboardEvent) => void) | null = null
let activePopstateHandler: (() => void) | null = null

/** 关闭由本 SDK 打开的页内模态框并清理 ESC 键盘与 popstate 监听（如存在）。 */
export function closeBpocModal(): void {
  if (typeof window !== 'undefined') {
    if (activeKeydownHandler !== null) {
      window.removeEventListener('keydown', activeKeydownHandler)
      activeKeydownHandler = null
    }
    if (activePopstateHandler !== null) {
      window.removeEventListener('popstate', activePopstateHandler)
      activePopstateHandler = null
    }
  }
  if (typeof document === 'undefined') return
  const old = document.getElementById(MODAL_CONTAINER_ID)
  if (old) old.remove()
}

function mountEmbedModal(url: string, title: string): void {
  if (typeof document === 'undefined' || !isSafeEmbedUrl(url)) return
  closeBpocModal()

  const overlay = document.createElement('div')
  overlay.id = MODAL_CONTAINER_ID
  overlay.setAttribute('role', 'dialog')
  overlay.setAttribute('aria-modal', 'true')
  overlay.style.cssText =
    'position:fixed;inset:0;z-index:99999;background:rgba(2,10,24,0.78);display:flex;align-items:center;justify-content:center;padding:18px;box-sizing:border-box;'

  const card = document.createElement('div')
  card.style.cssText =
    'width:min(1320px,96vw);height:min(820px,92vh);background:#061326;border:1px solid rgba(56,189,248,0.65);border-radius:10px;display:flex;flex-direction:column;overflow:hidden;box-shadow:0 24px 64px rgba(0,0,0,0.65);'

  const header = document.createElement('div')
  header.style.cssText =
    'display:flex;align-items:center;justify-content:space-between;padding:8px 14px;background:#0a2240;border-bottom:1px solid rgba(56,189,248,0.3);color:#e0f2fe;font:600 13px/1.4 system-ui,-apple-system,sans-serif;'

  const titleEl = document.createElement('span')
  titleEl.textContent = title

  const closeBtn = document.createElement('button')
  closeBtn.type = 'button'
  closeBtn.textContent = '✕ 关闭'
  closeBtn.style.cssText =
    'padding:4px 12px;border-radius:5px;border:1px solid rgba(248,113,113,0.7);background:rgba(127,29,29,0.55);color:#fee2e2;cursor:pointer;font-size:12px;'
  closeBtn.onclick = () => closeBpocModal()

  header.appendChild(titleEl)
  header.appendChild(closeBtn)

  const iframe = document.createElement('iframe')
  iframe.src = url
  iframe.title = title
  iframe.style.cssText = 'flex:1;width:100%;height:100%;border:0;background:#061326;'
  iframe.setAttribute('allow', 'autoplay; fullscreen')

  overlay.addEventListener('click', (evt) => {
    if (evt.target === overlay) closeBpocModal()
  })

  if (typeof window !== 'undefined') {
    activeKeydownHandler = (evt: KeyboardEvent) => {
      if (evt.key === 'Escape') {
        closeBpocModal()
      }
    }
    activePopstateHandler = () => closeBpocModal()
    window.addEventListener('keydown', activeKeydownHandler)
    window.addEventListener('popstate', activePopstateHandler)
  }

  card.appendChild(header)
  card.appendChild(iframe)
  overlay.appendChild(card)
  document.body.appendChild(overlay)
}

/**
 * 入口 1：打开操作日志纯动画三维复现（严守不动库、不控设备、单窗口切换红线）。
 * @returns 最终打开的目标 URL
 */
export function openTaskReplay(params: OpenTaskReplayParams): string {
  const url = buildTaskReplayUrl(params)
  const mode: BpocOpenMode = params.mode === 'modal-iframe' ? 'modal-iframe' : 'same-tab'
  if (mode === 'modal-iframe') {
    mountEmbedModal(url, `REPLAY · 操作日志纯动画复现 (${params.taskId}) · 不动库不控设备`)
  } else if (isSafeEmbedUrl(url) && typeof window !== 'undefined' && window.location?.assign) {
    window.location.assign(url)
  }
  return url
}

/**
 * 入口 2：按时间点提取硬盘 MP4 监控片段并按 startOffsetSec 精准起播。
 * 若未传 cameraCode 但传了 deviceCode/areaCode，会自动只读反查就近 cameraCode。
 * @returns 最终打开的目标 URL
 */
export async function openVideoClipByTime(params: OpenVideoClipParams): Promise<string> {
  let cam = (params.cameraCode || '').trim().toUpperCase()
  if (!cam && (params.deviceCode || params.areaCode)) {
    cam = await resolveCameraCodeByDeviceOrArea({
      systemCode: params.systemCode,
      deviceCode: params.deviceCode,
      areaCode: params.areaCode,
      projectId: params.projectId,
      regionId: params.regionId,
      dtsOrigin: params.dtsOrigin,
      scsOrigin: params.scsOrigin,
      fetchImpl: params.fetchImpl,
    })
  }
  const url = buildVideoClipUrl({ ...params, resolvedCameraCode: cam })
  const mode: BpocOpenMode = params.mode === 'modal-iframe' ? 'modal-iframe' : 'same-tab'
  if (mode === 'modal-iframe') {
    const camLabel = cam || params.deviceCode || params.areaCode || '自动匹配机位'
    mountEmbedModal(url, `只读监控 MP4 切片提取 · ${camLabel} @ ${params.targetTime}`)
  } else if (isSafeEmbedUrl(url) && typeof window !== 'undefined' && window.location?.assign) {
    window.location.assign(url)
  }
  return url
}
