/**
 * Project B 跨系统公共函数 SDK（纯 TS 零框架依赖，兼容 React 19 / Vue 3 / 原生 HTML）。
 *
 * 对齐第 27 次组会纪要与跨子域无痕体验强化（2027-01-02）：
 * 1. openTaskReplay：按 TaskID 打开操作日志纯动画三维复现（严守不动业务库、不碰真实设备红线），
 *    严格默认 mode='same-tab'（携带 returnUrl 与顶部「← 返回原系统」按钮），杜绝跨子域无痕弹窗撞 X-Frame-Options: DENY；
 * 2. openVideoClipByTime：按时间点提取硬盘 MP4 监控片段（仅传 deviceCode/areaCode 时自动反查就近 cameraCode）；
 *    支持直传短期路径租约 playUrl（/api/v1/dts/video/media/lease/...）原生 <video> 页内秒播；
 *    跨子域调用 mode='modal-iframe' 时自动探测是否已有 DTS_SESSION，未登录无痕态自动平滑降级为 'same-tab' 免登落地（绝不白屏拦截）；
 * 3. 严守单窗口切换规范：mode 仅支持 'same-tab' 或 'modal-iframe'，绝不使用 window.open(..., '_blank') 或 innerHTML。
 */

export type BpocSystemCode = 'PSMS' | 'WMS' | 'SCS' | 'EHMS' | 'DTS' | 'SYS' | string
export type BpocOpenMode = 'same-tab' | 'modal-iframe'

export interface OpenTaskReplayParams {
  taskId: string
  systemCode: BpocSystemCode
  projectId?: string
  regionId?: string
  focusTime?: string
  mode?: BpocOpenMode
  returnUrl?: string
  dtsOrigin?: string
}

export interface OpenVideoClipParams {
  systemCode: BpocSystemCode
  targetTime: string
  cameraCode?: string
  deviceCode?: string
  areaCode?: string
  taskId?: string
  projectId?: string
  regionId?: string
  preSec?: number
  postSec?: number
  mode?: BpocOpenMode
  returnUrl?: string
  dtsOrigin?: string
  scsOrigin?: string
  /** 可选：上游网关已签发的免跨站 Cookie 路径租约 MP4 地址（/api/v1/dts/video/media/lease/...） */
  directPlayUrl?: string
  /** 与 directPlayUrl 配合使用的片内起播偏移秒数 */
  startOffsetSec?: number
  fetchImpl?: typeof fetch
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
  const sameOrigin = typeof window !== 'undefined' && Boolean(window.location?.origin) && u.origin === window.location.origin
  const trustedHost =
    host === 'bproject.de5.net'
    || host.endsWith('.bproject.de5.net')
    || host === 'bpoc.internal'
    || host.endsWith('.bpoc.internal')
  return sameOrigin || trustedHost || isLoopback
}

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

export function isSafeDirectMediaUrl(raw?: string): boolean {
  const val = (raw || '').trim()
  if (!val || hasControlChars(val) || val.includes('..') || val.includes('\\')) return false
  if (val.startsWith('/api/v1/dts/video/media/')) return true
  try {
    const u = new URL(val)
    return isTrustedBpocUrl(u) && u.pathname.startsWith('/api/v1/dts/video/media/')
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

function isSameOriginAs(origin: string): boolean {
  const cleanOrigin = origin.replace(/\/+$/, '')
  return typeof window !== 'undefined' && Boolean(window.location?.origin) && window.location.origin === cleanOrigin
}

function buildSsoBridgeUrl(origin: string, nextPath: string, skipSso = false): string {
  const cleanOrigin = origin.replace(/\/+$/, '')
  if (skipSso || isSameOriginAs(cleanOrigin)) {
    return `${cleanOrigin}${nextPath}`
  }
  const qs = new URLSearchParams()
  qs.set('page', 'DTS:home')
  qs.set('next', nextPath)
  return `${cleanOrigin}/sso/start?${qs.toString()}`
}

/** 构造操作日志纯动画复现独立页 URL（纯函数，默认 same-tab 带 returnUrl，可用于 SSR / 单测 / 按钮 href）。 */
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

/**
 * 探测当前浏览器是否已持有目标 DTS 域名的有效 DTS_SESSION（只读 GET /api/v1/auth/me）。
 * 若跨子域无痕窗口尚未建立 DTS_SESSION，则避免在 iframe 内打开 /sso/start 触发门户 X-Frame-Options: DENY 白屏。
 */
export async function probeDtsSessionReady(
  dtsOrigin: string,
  fetchImpl?: typeof fetch,
): Promise<boolean> {
  if (isSameOriginAs(dtsOrigin)) return true
  const fetchFn = fetchImpl ?? (typeof fetch !== 'undefined' ? fetch : undefined)
  if (!fetchFn) return false
  try {
    const resp = await fetchFn(`${dtsOrigin.replace(/\/+$/, '')}/api/v1/auth/me`, {
      method: 'GET',
      credentials: 'include',
      headers: { Accept: 'application/json' },
    })
    return Boolean(resp && resp.ok)
  } catch {
    return false
  }
}

/** 当调用方只提供 deviceCode / areaCode 时，按优先级只读反查就近 cameraCode（先查 DTS/SCS 公共点位接口，失败返回空串由回放页自动再查）。 */
export async function resolveCameraCodeByDeviceOrArea(params: {
  systemCode: BpocSystemCode
  deviceCode?: string
  areaCode?: string
  projectId?: string
  regionId?: string
  dtsOrigin?: string
  scsOrigin?: string
  fetchImpl?: typeof fetch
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
  if (params.scsOrigin?.trim()) {
    const scsOrig = sanitizeTrustedBpocOrigin(params.scsOrigin, '')
    if (scsOrig) {
      candidates.push(`${scsOrig}/api/v1/video/cameras?${qs.toString()}`)
    }
  }

  for (const url of candidates) {
    try {
      const resp = await fetchFn(url, {
        method: 'GET',
        credentials: 'include',
        headers: { Accept: 'application/json' },
      })
      if (!resp.ok) continue
      const body = (await resp.json().catch(() => null)) as
        | {
            cameras?: Array<{ cameraCode?: string; cameraId?: string }>
            items?: Array<{ cameraCode?: string; cameraId?: string }>
            data?: Array<{ cameraCode?: string; cameraId?: string }> | { cameras?: Array<{ cameraCode?: string; cameraId?: string }> }
          }
        | null
      const list = Array.isArray(body?.cameras)
        ? body.cameras
        : Array.isArray(body?.items)
          ? body.items
          : Array.isArray(body?.data)
            ? body.data
            : body?.data && typeof body.data === 'object' && Array.isArray(body.data.cameras)
              ? body.data.cameras
              : []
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
export function buildVideoClipUrl(
  params: OpenVideoClipParams & { resolvedCameraCode?: string; skipSso?: boolean },
): string {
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
  return buildSsoBridgeUrl(origin, `/dts/video-wall?${nextQs.toString()}`, Boolean(params.skipSso))
}

const MODAL_CONTAINER_ID = '__bpoc_replay_video_modal__'
let activeKeydownHandler: ((evt: KeyboardEvent) => void) | null = null

/** 关闭由本 SDK 打开的页内模态框（如存在）。 */
export function closeBpocModal(): void {
  if (typeof document === 'undefined') return
  if (activeKeydownHandler && typeof window !== 'undefined') {
    window.removeEventListener('keydown', activeKeydownHandler)
    activeKeydownHandler = null
  }
  const old = document.getElementById(MODAL_CONTAINER_ID)
  if (old) old.remove()
}

function mountModalShell(title: string, fallbackSameTabUrl?: string): { card: HTMLDivElement } | null {
  if (typeof document === 'undefined') return null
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
    'display:flex;align-items:center;justify-content:space-between;gap:10px;padding:8px 14px;background:#0a2240;border-bottom:1px solid rgba(56,189,248,0.3);color:#e0f2fe;font:600 13px/1.4 system-ui,-apple-system,sans-serif;'

  const titleEl = document.createElement('span')
  titleEl.textContent = title

  const actions = document.createElement('div')
  actions.style.cssText = 'display:flex;align-items:center;gap:8px;'

  if (fallbackSameTabUrl) {
    const sameTabBtn = document.createElement('button')
    sameTabBtn.type = 'button'
    sameTabBtn.textContent = '同窗打开 ↗'
    sameTabBtn.style.cssText =
      'padding:4px 10px;border-radius:5px;border:1px solid rgba(56,189,248,0.65);background:rgba(14,116,144,0.45);color:#e0f2fe;cursor:pointer;font-size:12px;'
    sameTabBtn.onclick = () => {
      closeBpocModal()
      if (typeof window !== 'undefined' && window.location?.assign) {
        window.location.assign(fallbackSameTabUrl)
      }
    }
    actions.appendChild(sameTabBtn)
  }

  const closeBtn = document.createElement('button')
  closeBtn.type = 'button'
  closeBtn.textContent = '✕ 关闭 (ESC)'
  closeBtn.style.cssText =
    'padding:4px 12px;border-radius:5px;border:1px solid rgba(248,113,113,0.7);background:rgba(127,29,29,0.55);color:#fee2e2;cursor:pointer;font-size:12px;'
  closeBtn.onclick = () => closeBpocModal()

  actions.appendChild(closeBtn)
  header.appendChild(titleEl)
  header.appendChild(actions)
  card.appendChild(header)
  overlay.appendChild(card)

  overlay.addEventListener('click', (evt) => {
    if (evt.target === overlay) closeBpocModal()
  })
  if (typeof window !== 'undefined') {
    activeKeydownHandler = (evt: KeyboardEvent) => {
      if (evt.key === 'Escape') closeBpocModal()
    }
    window.addEventListener('keydown', activeKeydownHandler)
  }

  document.body.appendChild(overlay)
  return { card }
}

function mountEmbedModal(url: string, title: string, fallbackSameTabUrl?: string): void {
  const shell = mountModalShell(title, fallbackSameTabUrl)
  if (!shell) return
  const iframe = document.createElement('iframe')
  iframe.src = url
  iframe.title = title
  iframe.style.cssText = 'flex:1;width:100%;height:100%;border:0;background:#061326;'
  iframe.setAttribute('allow', 'autoplay; fullscreen')
  shell.card.appendChild(iframe)
}

function mountDirectVideoModal(
  mediaUrl: string,
  title: string,
  startOffsetSec?: number,
  fallbackSameTabUrl?: string,
): void {
  const shell = mountModalShell(title, fallbackSameTabUrl)
  if (!shell) return
  const wrap = document.createElement('div')
  wrap.style.cssText =
    'flex:1;display:flex;align-items:center;justify-content:center;background:#020617;padding:12px;box-sizing:border-box;'
  const video = document.createElement('video')
  video.src = mediaUrl
  video.controls = true
  video.playsInline = true
  video.preload = 'metadata'
  video.style.cssText = 'width:100%;height:100%;max-height:100%;background:#000;border-radius:6px;'
  if (typeof startOffsetSec === 'number' && Number.isFinite(startOffsetSec) && startOffsetSec > 0) {
    const seekSec = Math.max(0, startOffsetSec)
    video.addEventListener(
      'loadedmetadata',
      () => {
        if (Number.isFinite(video.duration) && seekSec < video.duration) {
          video.currentTime = seekSec
        }
      },
      { once: true },
    )
  }
  wrap.appendChild(video)
  shell.card.appendChild(wrap)
}

/**
 * 入口 1：打开操作日志纯动画三维复现（严守不动库、不控设备、单窗口切换红线）。
 * 严格默认 mode='same-tab'（携带 returnUrl 与顶部「← 返回原系统」）。
 * @returns 最终打开的目标 URL
 */
export function openTaskReplay(params: OpenTaskReplayParams): string {
  const mode: BpocOpenMode = params.mode === 'modal-iframe' ? 'modal-iframe' : 'same-tab'
  const url = buildTaskReplayUrl({ ...params, mode })
  if (mode === 'modal-iframe') {
    const fallbackUrl = buildTaskReplayUrl({ ...params, mode: 'same-tab' })
    mountEmbedModal(url, `REPLAY · 操作日志纯动画复现 (${params.taskId}) · 不动库不控设备`, fallbackUrl)
  } else if (typeof window !== 'undefined' && window.location?.assign) {
    window.location.assign(url)
  }
  return url
}

/**
 * 入口 2：按时间点提取硬盘 MP4 监控片段并按 startOffsetSec 精准起播。
 * - 若传入短期路径租约 directPlayUrl 且 mode='modal-iframe'，使用页内原生 <video> 秒播（免跨站 Cookie，零 X-Frame-Options 拦截）；
 * - 若跨子域请求 mode='modal-iframe' 但浏览器尚未建立 DTS_SESSION（无痕首跳），自动探测并平滑降级为 'same-tab'（带 returnUrl），绝不白屏拦截；
 * - 若未传 cameraCode 但传了 deviceCode/areaCode，自动只读反查就近 cameraCode。
 * @returns 最终打开的目标 URL（或租约媒体地址）
 */
export async function openVideoClipByTime(params: OpenVideoClipParams): Promise<string> {
  const origin = sanitizeTrustedBpocOrigin(params.dtsOrigin, resolveDefaultDtsOrigin())
  const requestedMode: BpocOpenMode = params.mode === 'modal-iframe' ? 'modal-iframe' : 'same-tab'

  // 1. 优先支持上游已签发的免跨站 Cookie 路径租约直播（零 iframe / 零 X-Frame-Options 风险）
  if (requestedMode === 'modal-iframe' && isSafeDirectMediaUrl(params.directPlayUrl)) {
    const mediaUrl = String(params.directPlayUrl).trim()
    const camLabel = (params.cameraCode || params.deviceCode || params.areaCode || '只读切片').trim()
    const fallbackUrl = buildVideoClipUrl({ ...params, mode: 'same-tab' })
    mountDirectVideoModal(
      mediaUrl,
      `只读监控 MP4 切片提取 · ${camLabel} @ ${params.targetTime}`,
      params.startOffsetSec,
      fallbackUrl,
    )
    return mediaUrl
  }

  let cam = (params.cameraCode || '').trim().toUpperCase()
  if (!cam && (params.deviceCode || params.areaCode)) {
    cam = await resolveCameraCodeByDeviceOrArea({
      systemCode: params.systemCode,
      deviceCode: params.deviceCode,
      areaCode: params.areaCode,
      projectId: params.projectId,
      regionId: params.regionId,
      dtsOrigin: origin,
      scsOrigin: params.scsOrigin,
      fetchImpl: params.fetchImpl,
    })
  }

  // 2. 跨子域浏览器请求 modal-iframe 时，检测 DTS_SESSION：无会话则平滑降级为同窗免登，彻底规避门户 X-Frame-Options: DENY 白屏
  let effectiveMode: BpocOpenMode = requestedMode
  let skipSso = false
  if (requestedMode === 'modal-iframe' && typeof window !== 'undefined' && !isSameOriginAs(origin)) {
    const sessionReady = await probeDtsSessionReady(origin, params.fetchImpl)
    if (sessionReady) {
      skipSso = true
    } else {
      effectiveMode = 'same-tab'
    }
  }

  const url = buildVideoClipUrl({
    ...params,
    dtsOrigin: origin,
    mode: effectiveMode,
    resolvedCameraCode: cam,
    skipSso,
  })
  if (effectiveMode === 'modal-iframe') {
    const camLabel = cam || params.deviceCode || params.areaCode || '自动匹配机位'
    const fallbackUrl = buildVideoClipUrl({ ...params, dtsOrigin: origin, mode: 'same-tab', resolvedCameraCode: cam })
    mountEmbedModal(url, `只读监控 MP4 切片提取 · ${camLabel} @ ${params.targetTime}`, fallbackUrl)
  } else if (typeof window !== 'undefined' && window.location?.assign) {
    window.location.assign(url)
  }
  return url
}
