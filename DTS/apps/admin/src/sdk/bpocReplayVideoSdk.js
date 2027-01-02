/**
 * Project B 跨系统公共函数 SDK（纯 JS ESM 零依赖版，与 bpocReplayVideoSdk.ts 保持 1:1 等价）。
 * - openTaskReplay({ taskId, projectId?, regionId?, focusTime?, systemCode, mode?, returnUrl?, dtsOrigin? })
 * - openVideoClipByTime({ systemCode, cameraCode?, deviceCode?, areaCode?, taskId?, targetTime, preSec?, postSec?, mode?, returnUrl?, dtsOrigin?, scsOrigin?, directPlayUrl?, startOffsetSec? })
 * 严守单窗切换红线：默认 mode='same-tab'（携带 returnUrl 与顶部返回原系统）；跨子域无痕态自动降级免 X-Frame-Options 白屏；绝不 window.open(..., '_blank')。
 */

function hasControlChars(raw) {
  for (let i = 0; i < raw.length; i += 1) {
    const code = raw.charCodeAt(i)
    if (code <= 0x1f || code === 0x7f) return true
  }
  return false
}

function isTrustedBpocUrl(u) {
  if (u.username || u.password) return false
  const host = u.hostname.toLowerCase()
  if (!host || host.endsWith('.')) return false
  const isLoopback = host === 'localhost' || host === '127.0.0.1' || host === '::1' || host === '[::1]'
  const protocolAllowed = u.protocol === 'https:' || (u.protocol === 'http:' && isLoopback)
  if (!protocolAllowed) return false
  const sameOrigin = typeof window !== 'undefined' && Boolean(window.location && window.location.origin) && u.origin === window.location.origin
  const trustedHost =
    host === 'bproject.de5.net'
    || host.endsWith('.bproject.de5.net')
    || host === 'bpoc.internal'
    || host.endsWith('.bpoc.internal')
  return sameOrigin || trustedHost || isLoopback
}

export function sanitizeTrustedBpocOrigin(raw, fallback) {
  const val = String(raw || '').trim()
  if (!val || hasControlChars(val)) return fallback
  try {
    const u = new URL(val)
    if (!isTrustedBpocUrl(u)) return fallback
    return u.origin.replace(/\/+$/, '')
  } catch {
    return fallback
  }
}

export function resolveDefaultDtsOrigin() {
  if (typeof window !== 'undefined' && window.location && window.location.hostname) {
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

export function sanitizeSafeReturnUrl(raw) {
  const val = String(raw || '').trim()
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

export function isSafeDirectMediaUrl(raw) {
  const val = String(raw || '').trim()
  if (!val || hasControlChars(val) || val.includes('..') || val.includes('\\')) return false
  if (val.startsWith('/api/v1/dts/video/media/')) return true
  try {
    const u = new URL(val)
    return isTrustedBpocUrl(u) && u.pathname.startsWith('/api/v1/dts/video/media/')
  } catch {
    return false
  }
}

function currentPageUrl() {
  if (typeof window !== 'undefined' && window.location && window.location.href) {
    return window.location.href
  }
  return ''
}

function isSameOriginAs(origin) {
  const cleanOrigin = origin.replace(/\/+$/, '')
  return typeof window !== 'undefined' && Boolean(window.location && window.location.origin) && window.location.origin === cleanOrigin
}

function buildSsoBridgeUrl(origin, nextPath, skipSso = false) {
  const cleanOrigin = origin.replace(/\/+$/, '')
  if (skipSso || isSameOriginAs(cleanOrigin)) {
    return `${cleanOrigin}${nextPath}`
  }
  const qs = new URLSearchParams()
  qs.set('page', 'DTS:home')
  qs.set('next', nextPath)
  return `${cleanOrigin}/sso/start?${qs.toString()}`
}

export function buildTaskReplayUrl(params) {
  const taskId = String((params && params.taskId) || '').trim()
  if (!taskId) {
    throw new Error('openTaskReplay 必须提供非空 taskId')
  }
  const origin = sanitizeTrustedBpocOrigin(params && params.dtsOrigin, resolveDefaultDtsOrigin())
  const mode = params && params.mode === 'modal-iframe' ? 'modal-iframe' : 'same-tab'
  const nextQs = new URLSearchParams()
  nextQs.set('replay', '1')
  nextQs.set('taskId', taskId)
  nextQs.set('systemCode', String((params && params.systemCode) || 'DTS').trim().toUpperCase())
  if (params && params.projectId && String(params.projectId).trim()) nextQs.set('projectId', String(params.projectId).trim())
  if (params && params.regionId && String(params.regionId).trim()) nextQs.set('regionId', String(params.regionId).trim())
  if (params && params.focusTime && String(params.focusTime).trim()) nextQs.set('focusTime', String(params.focusTime).trim())
  if (mode === 'modal-iframe') {
    nextQs.set('embed', '1')
  } else {
    const ret = sanitizeSafeReturnUrl(params && params.returnUrl !== undefined ? params.returnUrl : currentPageUrl())
    if (ret) nextQs.set('returnUrl', ret)
  }
  return buildSsoBridgeUrl(origin, `/dts/?${nextQs.toString()}`)
}

export async function probeDtsSessionReady(dtsOrigin, fetchImpl) {
  if (isSameOriginAs(dtsOrigin)) return true
  const fetchFn = fetchImpl || (typeof fetch !== 'undefined' ? fetch : null)
  if (!fetchFn) return false
  try {
    const resp = await fetchFn(`${String(dtsOrigin).replace(/\/+$/, '')}/api/v1/auth/me`, {
      method: 'GET',
      credentials: 'include',
      headers: { Accept: 'application/json' },
    })
    return Boolean(resp && resp.ok)
  } catch {
    return false
  }
}

export async function resolveCameraCodeByDeviceOrArea(params) {
  const dev = String((params && params.deviceCode) || '').trim()
  const area = String((params && params.areaCode) || '').trim()
  if (!dev && !area) return ''
  const fetchFn = (params && params.fetchImpl) || (typeof fetch !== 'undefined' ? fetch : null)
  if (!fetchFn) return ''

  const qs = new URLSearchParams()
  qs.set('systemCode', String((params && params.systemCode) || 'DTS').trim().toUpperCase())
  if (dev) qs.set('deviceCode', dev)
  if (area) qs.set('areaCode', area)
  if (params && params.projectId && String(params.projectId).trim()) qs.set('projectId', String(params.projectId).trim())
  if (params && params.regionId && String(params.regionId).trim()) qs.set('regionId', String(params.regionId).trim())

  const candidates = []
  const dtsOrigin = sanitizeTrustedBpocOrigin(params && params.dtsOrigin, resolveDefaultDtsOrigin())
  candidates.push(`${dtsOrigin}/api/v1/dts/video/cameras?${qs.toString()}`)
  if (params && params.scsOrigin && String(params.scsOrigin).trim()) {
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
      const body = await resp.json().catch(() => null)
      const list = body && Array.isArray(body.cameras)
        ? body.cameras
        : body && Array.isArray(body.items)
          ? body.items
          : body && Array.isArray(body.data)
            ? body.data
            : body && body.data && typeof body.data === 'object' && Array.isArray(body.data.cameras)
              ? body.data.cameras
              : []
      const first = list.find((c) => c && (c.cameraCode || c.cameraId))
      const code = String((first && (first.cameraCode || first.cameraId)) || '').trim().toUpperCase()
      if (code) return code
    } catch {
      // ignore
    }
  }
  return ''
}

export function buildVideoClipUrl(params) {
  const targetTime = String((params && params.targetTime) || '').trim()
  if (!targetTime) {
    throw new Error('openVideoClipByTime 必须提供非空 targetTime（ISO-8601 +08:00）')
  }
  const origin = sanitizeTrustedBpocOrigin(params && params.dtsOrigin, resolveDefaultDtsOrigin())
  const mode = params && params.mode === 'modal-iframe' ? 'modal-iframe' : 'same-tab'
  const cam = String((params && (params.resolvedCameraCode || params.cameraCode)) || '').trim().toUpperCase()

  const nextQs = new URLSearchParams()
  nextQs.set('mode', 'playback')
  nextQs.set('systemCode', String((params && params.systemCode) || 'DTS').trim().toUpperCase())
  nextQs.set('targetTime', targetTime)
  if (cam) nextQs.set('cameraCodes', cam)
  if (params && params.deviceCode && String(params.deviceCode).trim()) nextQs.set('deviceCode', String(params.deviceCode).trim())
  if (params && params.areaCode && String(params.areaCode).trim()) nextQs.set('areaCode', String(params.areaCode).trim())
  if (params && params.taskId && String(params.taskId).trim()) nextQs.set('taskId', String(params.taskId).trim())
  if (params && params.projectId && String(params.projectId).trim()) nextQs.set('projectId', String(params.projectId).trim())
  if (params && params.regionId && String(params.regionId).trim()) nextQs.set('regionId', String(params.regionId).trim())
  if (params && typeof params.preSec === 'number' && Number.isFinite(params.preSec)) nextQs.set('preSec', String(Math.max(0, Math.floor(params.preSec))))
  if (params && typeof params.postSec === 'number' && Number.isFinite(params.postSec)) nextQs.set('postSec', String(Math.max(0, Math.floor(params.postSec))))
  if (mode === 'modal-iframe') {
    nextQs.set('embed', '1')
  } else {
    const ret = sanitizeSafeReturnUrl(params && params.returnUrl !== undefined ? params.returnUrl : currentPageUrl())
    if (ret) nextQs.set('returnUrl', ret)
  }
  return buildSsoBridgeUrl(origin, `/dts/video-wall?${nextQs.toString()}`, Boolean(params && params.skipSso))
}

const MODAL_CONTAINER_ID = '__bpoc_replay_video_modal__'
let activeKeydownHandler = null

export function closeBpocModal() {
  if (typeof document === 'undefined') return
  if (activeKeydownHandler && typeof window !== 'undefined') {
    window.removeEventListener('keydown', activeKeydownHandler)
    activeKeydownHandler = null
  }
  const old = document.getElementById(MODAL_CONTAINER_ID)
  if (old) old.remove()
}

function mountModalShell(title, fallbackSameTabUrl) {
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
      if (typeof window !== 'undefined' && window.location && window.location.assign) {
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
    activeKeydownHandler = (evt) => {
      if (evt.key === 'Escape') closeBpocModal()
    }
    window.addEventListener('keydown', activeKeydownHandler)
  }

  document.body.appendChild(overlay)
  return { card }
}

function mountEmbedModal(url, title, fallbackSameTabUrl) {
  const shell = mountModalShell(title, fallbackSameTabUrl)
  if (!shell) return
  const iframe = document.createElement('iframe')
  iframe.src = url
  iframe.title = title
  iframe.style.cssText = 'flex:1;width:100%;height:100%;border:0;background:#061326;'
  iframe.setAttribute('allow', 'autoplay; fullscreen')
  shell.card.appendChild(iframe)
}

function mountDirectVideoModal(mediaUrl, title, startOffsetSec, fallbackSameTabUrl) {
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

export function openTaskReplay(params) {
  const mode = params && params.mode === 'modal-iframe' ? 'modal-iframe' : 'same-tab'
  const url = buildTaskReplayUrl({ ...(params || {}), mode })
  if (mode === 'modal-iframe') {
    const fallbackUrl = buildTaskReplayUrl({ ...(params || {}), mode: 'same-tab' })
    mountEmbedModal(url, `REPLAY · 操作日志纯动画复现 (${params.taskId}) · 不动库不控设备`, fallbackUrl)
  } else if (typeof window !== 'undefined' && window.location && window.location.assign) {
    window.location.assign(url)
  }
  return url
}

export async function openVideoClipByTime(params) {
  const origin = sanitizeTrustedBpocOrigin(params && params.dtsOrigin, resolveDefaultDtsOrigin())
  const requestedMode = params && params.mode === 'modal-iframe' ? 'modal-iframe' : 'same-tab'

  if (requestedMode === 'modal-iframe' && isSafeDirectMediaUrl(params && params.directPlayUrl)) {
    const mediaUrl = String(params.directPlayUrl).trim()
    const camLabel = String((params && (params.cameraCode || params.deviceCode || params.areaCode)) || '只读切片').trim()
    const fallbackUrl = buildVideoClipUrl({ ...(params || {}), dtsOrigin: origin, mode: 'same-tab' })
    mountDirectVideoModal(
      mediaUrl,
      `只读监控 MP4 切片提取 · ${camLabel} @ ${params.targetTime}`,
      params && params.startOffsetSec,
      fallbackUrl,
    )
    return mediaUrl
  }

  let cam = String((params && params.cameraCode) || '').trim().toUpperCase()
  if (!cam && params && (params.deviceCode || params.areaCode)) {
    cam = await resolveCameraCodeByDeviceOrArea({ ...(params || {}), dtsOrigin: origin })
  }

  let effectiveMode = requestedMode
  let skipSso = false
  if (requestedMode === 'modal-iframe' && typeof window !== 'undefined' && !isSameOriginAs(origin)) {
    const sessionReady = await probeDtsSessionReady(origin, params && params.fetchImpl)
    if (sessionReady) {
      skipSso = true
    } else {
      effectiveMode = 'same-tab'
    }
  }

  const url = buildVideoClipUrl({
    ...(params || {}),
    dtsOrigin: origin,
    mode: effectiveMode,
    resolvedCameraCode: cam,
    skipSso,
  })
  if (effectiveMode === 'modal-iframe') {
    const camLabel = cam || (params && (params.deviceCode || params.areaCode)) || '自动匹配机位'
    const fallbackUrl = buildVideoClipUrl({ ...(params || {}), dtsOrigin: origin, mode: 'same-tab', resolvedCameraCode: cam })
    mountEmbedModal(url, `只读监控 MP4 切片提取 · ${camLabel} @ ${params.targetTime}`, fallbackUrl)
  } else if (typeof window !== 'undefined' && window.location && window.location.assign) {
    window.location.assign(url)
  }
  return url
}
