import { apiRequest } from './http'

/** 公共视频函数入参对齐的片段描述（与后端 VideoSegmentService.VideoSegment 一致）。 */
export interface VideoSegment {
  systemCode: string
  cameraCode: string
  cameraName: string | null
  deviceCode: string | null
  areaCode: string | null
  startTime: string | null
  endTime: string | null
  streamUrl: string | null
  playbackAvailable: boolean
  sourceStatus: 'ONLINE' | 'NO_STREAM_CONFIGURED' | 'SIMULATED_PLACEHOLDER' | string
  fallbackHint: string | null
  attributionFallback: boolean
}

export interface VideoSegmentResult {
  segments: VideoSegment[]
  lookupElapsedMs: number
  warnings: string[]
  systemCode: string
  queriedAt: string
}

export interface VideoSegmentQuery {
  systemCode?: string | undefined
  cameraCode?: string | undefined
  deviceCode?: string | undefined
  areaCode?: string | undefined
  startTime?: string | undefined
  endTime?: string | undefined
}

const KEYS = ['systemCode', 'cameraCode', 'deviceCode', 'areaCode', 'startTime', 'endTime'] as const

function toQuery(q: VideoSegmentQuery): string {
  const s = new URLSearchParams()
  for (const key of KEYS) {
    const value = q[key]
    if (value?.trim()) s.set(key, value.trim())
  }
  const text = s.toString()
  return text ? '?' + text : ''
}

/** 只读视频片段查询：仅 GET，绝不发送任何控制写请求（★1.3.1）。 */
export const videoSegmentApi = {
  segments: (query: VideoSegmentQuery) =>
    apiRequest<VideoSegmentResult>('/video/segments' + toQuery(query)),
}
