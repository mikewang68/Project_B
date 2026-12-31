/**
 * Project B 跨系统公共函数 SDK（纯 JS ESM 零依赖版，供 React 19 / Vue 3 / 原生 HTML 直接引入）。
 * 与 bpocReplayVideoSdk.ts 保持 1:1 等价：
 * - openTaskReplay({ taskId, projectId?, regionId?, focusTime?, systemCode, mode?, returnUrl?, dtsOrigin? })
 * - openVideoClipByTime({ systemCode, cameraCode?, deviceCode?, areaCode?, taskId?, targetTime, preSec?, postSec?, mode?, returnUrl?, dtsOrigin?, scsOrigin? })
 * 严守单窗切换红线：默认 mode='same-tab'（同窗跳转带回跳），可选 'modal-iframe'（页内模态框），绝不 window.open(..., '_blank')。
 */

export function resolveDefaultDtsOrigin() {
  if (typeof window !== 'undefined' && window.location && window.location.hostname) {
    const host = window.location.hostname.toLowerCase()
    if (host === 'bproject.de5.net' || host.endsWith('.bproject.de5.net')) {
      return 'https://dts.bproject.de5.net'
    }
    if (host === 'dts.bpoc.internal' || host === 'dts.bproject.de5.net') {
      return window.location.origin
    }
  }
  return 'https://dts.bpoc.internal'
}

function sanitizeSafeReturnUrl(raw) {
  const val = String(raw || '').trim()
  if (!val) return ''
  if (val.startsWith('/')) return val
  try {
    const u = new URL(val)
    if (u.protocol === 'https:' || u.protocol === 'http:') return u.toString()
  } catch {
    return ''
  }
  return ''
}

function currentPageUrl() {
  if (typeof window !== 'undefined' && window.location && window.location.href) {
    return window.location.href
  }
  return ''
}

function buildSsoBridgeUrl(origin, nextPath) {
  const cleanOrigin = origin.replace(/\/+$/, '')
  if (typeof window !== 'undefined' && window.location && window.location.origin === cleanOrigin) {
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
  const origin = String((params && params.dtsOrigin) || resolveDefaultDtsOrigin()).replace(/\/+$/, '')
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
  const dtsOrigin = String((params && params.dtsOrigin) || resolveDefaultDtsOrigin()).replace(/\/+$/, '')
  candidates.push(`${dtsOrigin}/api/v1/dts/video/cameras?${qs.toString()}`)
  if (params && params.scsOrigin && String(params.scsOrigin).trim()) {
    candidates.push(`${String(params.scsOrigin).trim().replace(/\/+$/, '')}/api/v1/video/cameras?${qs.toString()}`)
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
      const list = body && Array.isArray(body.cameras) ? body.cameras : body && Array.isArray(body.data) ? body.data : []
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
  const origin = String((params && params.dtsOrigin) || resolveDefaultDtsOrigin()).replace(/\/+$/, '')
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
  return buildSsoBridgeUrl(origin, `/dts/video-wall?${nextQs.toString()}`)
}

const MODAL_CONTAINER_ID = '__bpoc_replay_video_modal__'

export function closeBpocModal() {
  if (typeof document === 'undefined') return
  const old = document.getElementById(MODAL_CONTAINER_ID)
  if (old) old.remove()
}

function mountEmbedModal(url, title) {
  if (typeof document === 'undefined') return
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

  card.appendChild(header)
  card.appendChild(iframe)
  overlay.appendChild(card)
  document.body.appendChild(overlay)
}

export function openTaskReplay(params) {
  const url = buildTaskReplayUrl(params)
  const mode = params && params.mode === 'modal-iframe' ? 'modal-iframe' : 'same-tab'
  if (mode === 'modal-iframe') {
    mountEmbedModal(url, `REPLAY · 操作日志纯动画复现 (${params.taskId}) · 不动库不控设备`)
  } else if (typeof window !== 'undefined' && window.location && window.location.assign) {
    window.location.assign(url)
  }
  return url
}

export async function openVideoClipByTime(params) {
  let cam = String((params && params.cameraCode) || '').trim().toUpperCase()
  if (!cam && params && (params.deviceCode || params.areaCode)) {
    cam = await resolveCameraCodeByDeviceOrArea(params)
  }
  const url = buildVideoClipUrl({ ...(params || {}), resolvedCameraCode: cam })
  const mode = params && params.mode === 'modal-iframe' ? 'modal-iframe' : 'same-tab'
  if (mode === 'modal-iframe') {
    const camLabel = cam || (params && (params.deviceCode || params.areaCode)) || '自动匹配机位'
    mountEmbedModal(url, `只读监控 MP4 切片提取 · ${camLabel} @ ${params.targetTime}`)
  } else if (typeof window !== 'undefined' && window.location && window.location.assign) {
    window.location.assign(url)
  }
  return url
}
