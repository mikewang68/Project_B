/**
 * 监控视频公共调用函数 SDK（契约三 / SYS-E-12，纯 TS 零框架依赖）。
 *
 * 三种跨系统分发形态之一：Vue 3（WMS/SCS/DTS）、React 19（PSMS）、原生 HTML/JS（EHMS）均可直接调用。
 * 严守只监不控红线：所有接口均为 HTTP GET，仅支持实时预览与按时间段录像检索回放，不封装任何云台控制指令。
 */

export type VideoStreamProfile = 'SUB' | 'MAIN'
export type VideoStreamProtocol = 'WEBRTC' | 'HTTP_FLV' | 'HLS' | 'MP4' | 'MJPEG' | 'SNAPSHOT' | 'IFRAME' | 'UNBOUND'
export type VideoGridCount = 1 | 4 | 8 | 9 | 16

export interface VideoPolicyConfig {
  defaultGrid: VideoGridCount
  defaultProfile: VideoStreamProfile
  preferProtocol: VideoStreamProtocol
  subBitrateMbps: number
  mainBitrateMbps: number
  gopSec: number
  recordMode: string
  retentionDays: number
  preEventSec: number
  postEventSec: number
  totalCount?: number
  segmentDurationSec?: number
  namingPattern?: string
  configuredMappingsCount?: number
  source: 'SYS_CONFIG' | 'FALLBACK_DEFAULT' | string
  configVersion?: number | null
}

export interface VideoCameraMeta {
  cameraId: string
  cameraCode: string
  name: string
  nameZh?: string
  nameEn?: string
  sourceSystem: string
  areaCode: string
  locationName: string
  deviceCodes?: string[]
  enabled?: boolean
  calibrationStatus?: 'CALIBRATED' | 'PENDING_CALIBRATION' | string
  online: boolean
  status: string
  supportedProfiles: VideoStreamProfile[]
  supportedProtocols: VideoStreamProtocol[]
  codec: string
  streamProtocol: VideoStreamProtocol
  streamUrl: string | null
  bindingStatus: 'READY' | 'UNBOUND' | 'UNBOUND_RAW_RTSP' | string
  dataSource: string
  cadX?: number | null
  cadY?: number | null
  cadZ?: number | null
  latestAiEvent?: {
    eventId: string
    type: string
    confidence: number
    riskCode: string
    detectedAt: string
  } | null
}

export interface VideoCameraListResult {
  ok: boolean
  unauthorized?: boolean
  totalConfiguredCount?: number
  count: number
  cameras: VideoCameraMeta[]
  videoConfig: VideoPolicyConfig
  storageEstimateNote?: string
  errorMessage?: string
}

export interface LiveStreamSession {
  ok: boolean
  unauthorized?: boolean
  cameraCode: string
  cameraName?: string
  status: 'READY' | 'UNBOUND' | 'UNBOUND_RAW_RTSP' | 'ERROR' | string
  playUrl: string | null
  protocol: VideoStreamProtocol
  requestedProtocol?: VideoStreamProtocol
  profile: VideoStreamProfile
  codec?: string
  width?: number
  height?: number
  bitrateKbps?: number
  gopSec?: number
  taskId?: string | null
  unboundReason?: string | null
  readOnlyNotice?: string
}

export interface VideoSegment {
  cameraId: string
  cameraCode?: string
  clipId: string
  fileName?: string
  startTime: string
  endTime: string
  durationSec?: number
  profile: VideoStreamProfile
  codec: string
  sizeBytes?: number
  playUrl?: string
  type: 'TIMED' | 'EVENT'
}

export interface VideoRecordingsResult {
  ok: boolean
  unauthorized?: boolean
  cameraCode: string
  cameraName?: string
  startTime: string
  endTime: string
  upstreamStatus: 'READY' | 'RECORDING_GAP' | 'UNBOUND_NVR' | 'ERROR' | string
  segments: VideoSegment[]
  retentionDays?: number
  recordMode?: string
  segmentDurationSec?: number
  namingPattern?: string
  note?: string
}

export interface PlaybackSession {
  ok: boolean
  unauthorized?: boolean
  cameraCode: string
  cameraName?: string
  clipId?: string | null
  taskId?: string | null
  targetTime?: string | null
  startTime: string
  endTime: string
  clipStartTime?: string
  clipEndTime?: string
  durationSec: number
  sizeBytes?: number
  startOffsetSec?: number
  windowStartOffsetSec?: number
  preEventSec?: number
  postEventSec?: number
  matchedSegmentsCount?: number
  status: 'READY' | 'RECORDING_GAP' | 'UNBOUND_NVR' | 'EXPORTING' | 'ERROR' | string
  playUrl: string | null
  format: 'HLS' | 'MP4' | 'WEBRTC' | string
  seekable: boolean
  rangeSupported?: boolean
  speedSupported?: number[]
  message?: string
}

export interface VideoApiOptions {
  apiBase?: string
  fetchImpl?: typeof fetch
}

export const DEFAULT_VIDEO_POLICY: VideoPolicyConfig = {
  defaultGrid: 8,
  defaultProfile: 'SUB',
  preferProtocol: 'WEBRTC',
  subBitrateMbps: 2,
  mainBitrateMbps: 4,
  gopSec: 2,
  recordMode: 'SUB_CONT_MAIN_EVENT',
  retentionDays: 15,
  preEventSec: 15,
  postEventSec: 30,
  totalCount: 8,
  segmentDurationSec: 180,
  namingPattern: '{cameraCode}_{startCST}_{endCST}.mp4',
  source: 'FALLBACK_DEFAULT',
}

export function normalizeGridCount(raw: number | string | undefined): VideoGridCount {
  const n = Number(raw)
  if (n === 1 || n === 4 || n === 8 || n === 9 || n === 16) return n
  return 8
}

function toIsoParam(t: string | number): string {
  if (typeof t === 'number') return new Date(t).toISOString()
  return String(t || '').trim()
}

function resolveApiBase(opts?: VideoApiOptions): string {
  return (opts?.apiBase || '/api/v1/dts/video').replace(/\/+$/, '')
}

function resolveFetch(opts?: VideoApiOptions): typeof fetch {
  return opts?.fetchImpl ?? fetch
}

/** 1. 获取点位元数据列表（SYS-E-12: CAM_META；支持按 areaCode 或 deviceCode 匹配就近摄像头） */
export async function fetchVideoCameras(
  query: { systemCode: string; projectId?: string; regionId?: string; areaCode?: string; deviceCode?: string },
  opts?: VideoApiOptions,
): Promise<VideoCameraListResult> {
  const qs = new URLSearchParams()
  qs.set('systemCode', query.systemCode || 'DTS')
  if (query.projectId) qs.set('projectId', query.projectId)
  if (query.regionId) qs.set('regionId', query.regionId)
  if (query.areaCode) qs.set('areaCode', query.areaCode)
  if (query.deviceCode) qs.set('deviceCode', query.deviceCode)
  const url = `${resolveApiBase(opts)}/cameras?${qs.toString()}`

  const resp = await resolveFetch(opts)(url, {
    method: 'GET',
    credentials: 'include',
    headers: { Accept: 'application/json' },
  })
  if (resp.status === 401) {
    return {
      ok: false,
      unauthorized: true,
      count: 0,
      cameras: [],
      videoConfig: { ...DEFAULT_VIDEO_POLICY },
      errorMessage: '未登录或统一会话已过期，请经门户免登访问。',
    }
  }
  const body = (await resp.json().catch(() => ({}))) as Partial<VideoCameraListResult>
  if (!resp.ok || !body.ok) {
    return {
      ok: false,
      count: 0,
      cameras: [],
      videoConfig: { ...DEFAULT_VIDEO_POLICY },
      errorMessage: body.errorMessage || `摄像头台账加载失败（HTTP ${resp.status}）`,
    }
  }
  return {
    ok: true,
    totalConfiguredCount: body.totalConfiguredCount ?? body.count ?? (body.cameras?.length ?? 0),
    count: body.count ?? (body.cameras?.length ?? 0),
    cameras: Array.isArray(body.cameras) ? body.cameras : [],
    videoConfig: {
      ...DEFAULT_VIDEO_POLICY,
      ...(body.videoConfig || {}),
      defaultGrid: normalizeGridCount(body.videoConfig?.defaultGrid),
    },
    storageEstimateNote: body.storageEstimateNote,
  }
}

/** 2. 获取实时预览流会话（SYS-E-12: CAM_LINK） */
export async function openLiveStream(
  params: {
    systemCode: string
    cameraCode: string
    profile?: VideoStreamProfile
    protocol?: VideoStreamProtocol
    taskId?: string
    projectId?: string
    regionId?: string
  },
  opts?: VideoApiOptions,
): Promise<LiveStreamSession> {
  const qs = new URLSearchParams()
  qs.set('systemCode', params.systemCode || 'DTS')
  qs.set('cameraCode', params.cameraCode)
  if (params.profile) qs.set('profile', params.profile)
  if (params.protocol) qs.set('protocol', params.protocol)
  if (params.taskId) qs.set('taskId', params.taskId)
  if (params.projectId) qs.set('projectId', params.projectId)
  if (params.regionId) qs.set('regionId', params.regionId)
  const url = `${resolveApiBase(opts)}/live-url?${qs.toString()}`

  const resp = await resolveFetch(opts)(url, {
    method: 'GET',
    credentials: 'include',
    headers: { Accept: 'application/json' },
  })
  if (resp.status === 401) {
    return {
      ok: false,
      unauthorized: true,
      cameraCode: params.cameraCode,
      status: 'ERROR',
      playUrl: null,
      protocol: params.protocol || 'WEBRTC',
      profile: params.profile || 'SUB',
      unboundReason: '未登录或统一会话已过期（401）',
    }
  }
  const body = (await resp.json().catch(() => ({}))) as Partial<LiveStreamSession> & { message?: string }
  return {
    ok: Boolean(resp.ok && body.ok),
    cameraCode: body.cameraCode || params.cameraCode,
    cameraName: body.cameraName,
    status: body.status || (resp.ok ? 'UNBOUND' : 'ERROR'),
    playUrl: body.playUrl ?? null,
    protocol: body.protocol || params.protocol || 'UNBOUND',
    requestedProtocol: body.requestedProtocol,
    profile: body.profile || params.profile || 'SUB',
    codec: body.codec || 'H264',
    width: body.width,
    height: body.height,
    bitrateKbps: body.bitrateKbps,
    gopSec: body.gopSec,
    taskId: body.taskId ?? params.taskId ?? null,
    unboundReason: body.unboundReason ?? body.message ?? null,
    readOnlyNotice: body.readOnlyNotice,
  }
}

/** 3. 按时间段检索历史录像分段（SYS-E-12: VIDEO_CLIP） */
export async function searchVideoRecordings(
  query: {
    systemCode: string
    cameraCode: string
    startTime: string | number
    endTime: string | number
    streamType?: 'TIMED' | 'EVENT' | 'ALL'
    projectId?: string
    regionId?: string
  },
  opts?: VideoApiOptions,
): Promise<VideoRecordingsResult> {
  const st = toIsoParam(query.startTime)
  const et = toIsoParam(query.endTime)
  const qs = new URLSearchParams()
  qs.set('systemCode', query.systemCode || 'DTS')
  qs.set('cameraCode', query.cameraCode)
  qs.set('startTime', st)
  qs.set('endTime', et)
  if (query.streamType) qs.set('streamType', query.streamType)
  if (query.projectId) qs.set('projectId', query.projectId)
  if (query.regionId) qs.set('regionId', query.regionId)
  const url = `${resolveApiBase(opts)}/recordings?${qs.toString()}`

  const resp = await resolveFetch(opts)(url, {
    method: 'GET',
    credentials: 'include',
    headers: { Accept: 'application/json' },
  })
  if (resp.status === 401) {
    return {
      ok: false,
      unauthorized: true,
      cameraCode: query.cameraCode,
      startTime: st,
      endTime: et,
      upstreamStatus: 'ERROR',
      segments: [],
      note: '未登录或统一会话已过期（401）',
    }
  }
  const body = (await resp.json().catch(() => ({}))) as Partial<VideoRecordingsResult> & { message?: string }
  return {
    ok: Boolean(resp.ok && body.ok),
    cameraCode: body.cameraCode || query.cameraCode,
    cameraName: body.cameraName,
    startTime: st,
    endTime: et,
    upstreamStatus: body.upstreamStatus || (resp.ok ? 'UNBOUND_NVR' : 'ERROR'),
    segments: Array.isArray(body.segments) ? body.segments : [],
    retentionDays: body.retentionDays,
    recordMode: body.recordMode,
    note: body.note ?? body.message,
  }
}

/** 4. 按时间段或目标时刻签发历史录像回放会话（SYS-E-12: VIDEO_CLIP，支持 startOffsetSec 精准起播） */
export async function openVideoPlayback(
  params: {
    systemCode: string
    cameraCode: string
    startTime?: string | number
    endTime?: string | number
    targetTime?: string | number
    preSec?: number
    postSec?: number
    clipId?: string
    taskId?: string
    projectId?: string
    regionId?: string
  },
  opts?: VideoApiOptions,
): Promise<PlaybackSession> {
  const st = params.startTime !== undefined ? toIsoParam(params.startTime) : ''
  const et = params.endTime !== undefined ? toIsoParam(params.endTime) : ''
  const tt = params.targetTime !== undefined ? toIsoParam(params.targetTime) : ''
  const qs = new URLSearchParams()
  qs.set('systemCode', params.systemCode || 'DTS')
  qs.set('cameraCode', params.cameraCode)
  if (st) qs.set('startTime', st)
  if (et) qs.set('endTime', et)
  if (tt) qs.set('targetTime', tt)
  if (params.preSec !== undefined) qs.set('preSec', String(params.preSec))
  if (params.postSec !== undefined) qs.set('postSec', String(params.postSec))
  if (params.clipId) qs.set('clipId', params.clipId)
  if (params.taskId) qs.set('taskId', params.taskId)
  if (params.projectId) qs.set('projectId', params.projectId)
  if (params.regionId) qs.set('regionId', params.regionId)
  const url = `${resolveApiBase(opts)}/playback-url?${qs.toString()}`

  const resp = await resolveFetch(opts)(url, {
    method: 'GET',
    credentials: 'include',
    headers: { Accept: 'application/json' },
  })
  if (resp.status === 401) {
    return {
      ok: false,
      unauthorized: true,
      cameraCode: params.cameraCode,
      startTime: st,
      endTime: et,
      targetTime: tt || null,
      durationSec: 0,
      startOffsetSec: 0,
      status: 'ERROR',
      playUrl: null,
      format: 'MP4',
      seekable: false,
      message: '未登录或统一会话已过期（401）',
    }
  }
  const body = (await resp.json().catch(() => ({}))) as Partial<PlaybackSession> & { message?: string }
  return {
    ok: Boolean(resp.ok && body.ok),
    cameraCode: body.cameraCode || params.cameraCode,
    cameraName: body.cameraName,
    clipId: body.clipId ?? params.clipId ?? null,
    taskId: body.taskId ?? params.taskId ?? null,
    targetTime: body.targetTime ?? (tt || null),
    startTime: body.startTime || st,
    endTime: body.endTime || et,
    clipStartTime: body.clipStartTime,
    clipEndTime: body.clipEndTime,
    durationSec: body.durationSec ?? 0,
    sizeBytes: body.sizeBytes,
    startOffsetSec: body.startOffsetSec ?? 0,
    windowStartOffsetSec: body.windowStartOffsetSec,
    preEventSec: body.preEventSec,
    postEventSec: body.postEventSec,
    matchedSegmentsCount: body.matchedSegmentsCount,
    status: body.status || (resp.ok ? 'UNBOUND_NVR' : 'ERROR'),
    playUrl: body.playUrl ?? null,
    format: body.format || 'MP4',
    seekable: Boolean(body.seekable),
    rangeSupported: body.rangeSupported,
    speedSupported: body.speedSupported ?? [0.5, 1, 2, 4],
    message: body.message,
  }
}

/** 中等码流带宽与存储定量测算工具（对齐契约三第 4 节公式：1Mbps 连续录 1 天 = 10.8 GB 十进制） */
export function calcVideoStorageEstimate(params: {
  cameraCount: number
  bitrateMbps: number
  days: number
  liveWallCount?: number
}): {
  logicalGb: number
  logicalTb: number
  ceph3xTb: number
  liveWallBandwidthMbps: number
  liveWallWithOverheadMbps: number
} {
  const cams = Math.max(1, params.cameraCount)
  const mbps = Math.max(0.1, params.bitrateMbps)
  const days = Math.max(1, params.days)
  const wall = Math.max(1, params.liveWallCount ?? 8)
  const logicalGb = (mbps * 86400 * days * cams) / 8 / 1000
  const logicalTb = logicalGb / 1000
  const ceph3xTb = logicalTb * 3
  const liveWallBandwidthMbps = mbps * wall
  const liveWallWithOverheadMbps = liveWallBandwidthMbps * 1.15
  return { logicalGb, logicalTb, ceph3xTb, liveWallBandwidthMbps, liveWallWithOverheadMbps }
}

/** 构造供 React 19（PSMS）/ 原生 HTML（EHMS）iframe 嵌入的视频监控中心独立页 URL */
export function buildVideoEmbedUrl(params: {
  origin?: string
  systemCode: string
  cameraCodes?: string[]
  mode?: 'live' | 'playback'
  grid?: VideoGridCount
  startTime?: string
  endTime?: string
  taskId?: string
  projectId?: string
  regionId?: string
}): string {
  const origin = (params.origin || 'https://dts.bpoc.internal').replace(/\/+$/, '')
  const qs = new URLSearchParams()
  qs.set('embed', '1')
  qs.set('systemCode', params.systemCode || 'DTS')
  if (params.cameraCodes && params.cameraCodes.length > 0) {
    qs.set('cameraCodes', params.cameraCodes.join(','))
  }
  if (params.mode) qs.set('mode', params.mode)
  if (params.grid) qs.set('grid', String(normalizeGridCount(params.grid)))
  if (params.startTime) qs.set('startTime', params.startTime)
  if (params.endTime) qs.set('endTime', params.endTime)
  if (params.taskId) qs.set('taskId', params.taskId)
  if (params.projectId) qs.set('projectId', params.projectId)
  if (params.regionId) qs.set('regionId', params.regionId)
  return `${origin}/dts/video-wall?${qs.toString()}`
}
