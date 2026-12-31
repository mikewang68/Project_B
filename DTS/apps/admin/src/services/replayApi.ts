/**
 * DTS 回放与自身点击埋点纯 GET API 客户端。
 * 严格经过 assertReplayRequestAllowed 守卫，所有请求 method === 'GET' 且 credentials: 'include'。
 */
import {
  assertReplayRequestAllowed,
  type ReplayTaskListResponse,
  type ReplayTimelineResponse,
} from './replayTimelineAdapter.ts'

const REPLAY_API_PREFIX = '/api/v1/dts/replay'

export type DtsTelemetryAction =
  | 'play'
  | 'pause'
  | 'seek'
  | 'rate_change'
  | 'prev_step'
  | 'next_step'
  | 'jump_step'
  | 'exception_locate'
  | 'open_panel'
  | 'close_panel'
  | 'exit_replay'
  | 'select_device'
  | 'select_task'
  | 'jump_wms'
  | 'jump_scs'
  | 'jump_psms'
  | 'jump_ehms'
  | 'open_video'
  | 'video_grid'
  | 'video_zoom'
  | 'video_playback'
  | 'video_extract'

export interface ReplayTimelineFetchResult {
  ok: boolean
  status: number
  unauthorized: boolean
  loadDurationMs: number
  data?: ReplayTimelineResponse
  errorMessage?: string
}

export async function fetchReplayTasks(params?: {
  projectId?: string
  regionId?: string
  keyword?: string
  limit?: number
}): Promise<ReplayTaskListResponse> {
  const qs = new URLSearchParams()
  if (params?.projectId?.trim()) qs.set('projectId', params.projectId.trim())
  if (params?.regionId?.trim()) qs.set('regionId', params.regionId.trim())
  if (params?.keyword?.trim()) qs.set('keyword', params.keyword.trim())
  if (params?.limit) qs.set('limit', String(params.limit))
  const url = `${REPLAY_API_PREFIX}/tasks${qs.toString() ? `?${qs.toString()}` : ''}`
  assertReplayRequestAllowed('GET', url)

  const resp = await fetch(url, { method: 'GET', credentials: 'include', headers: { Accept: 'application/json' } })
  if (resp.status === 401) {
    return {
      ok: false,
      sysReachable: false,
      sysConfigured: true,
      sysError: '当前浏览器尚未建立 DTS 统一登录会话（401），请通过统一门户免登进入。',
      count: 0,
      tasks: [],
      unauthorized: true,
    }
  }
  const body = (await resp.json().catch(() => ({}))) as Partial<ReplayTaskListResponse>
  if (!resp.ok || !body.ok) {
    return {
      ok: false,
      sysReachable: false,
      sysConfigured: Boolean(body.sysConfigured),
      sysError: body.sysError || `任务索引加载失败（HTTP ${resp.status}）`,
      count: 0,
      tasks: [],
    }
  }
  return {
    ok: true,
    sysReachable: Boolean(body.sysReachable),
    sysConfigured: Boolean(body.sysConfigured),
    sysError: body.sysError ?? null,
    count: body.count ?? (body.tasks?.length ?? 0),
    tasks: Array.isArray(body.tasks) ? body.tasks : [],
  }
}

export async function fetchReplayTimeline(
  taskId: string,
  params?: { projectId?: string; regionId?: string },
): Promise<ReplayTimelineFetchResult> {
  const tid = (taskId || '').trim()
  const qs = new URLSearchParams()
  if (params?.projectId?.trim()) qs.set('projectId', params.projectId.trim())
  if (params?.regionId?.trim()) qs.set('regionId', params.regionId.trim())
  const url = `${REPLAY_API_PREFIX}/tasks/${encodeURIComponent(tid)}/timeline${qs.toString() ? `?${qs.toString()}` : ''}`
  assertReplayRequestAllowed('GET', url)

  const startedAt = typeof performance !== 'undefined' ? performance.now() : Date.now()
  try {
    const resp = await fetch(url, { method: 'GET', credentials: 'include', headers: { Accept: 'application/json' } })
    const elapsed = Math.round((typeof performance !== 'undefined' ? performance.now() : Date.now()) - startedAt)
    if (resp.status === 401) {
      return {
        ok: false,
        status: 401,
        unauthorized: true,
        loadDurationMs: elapsed,
        errorMessage: '未登录或 DTS 统一会话已过期，请点击下方按钮免登后自动回放。',
      }
    }
    const body = (await resp.json().catch(() => ({}))) as Partial<ReplayTimelineResponse> & { message?: string }
    if (!resp.ok || !body.ok) {
      return {
        ok: false,
        status: resp.status,
        unauthorized: false,
        loadDurationMs: elapsed,
        errorMessage: body.message || `任务 ${tid} 时间轴加载失败（HTTP ${resp.status}）`,
      }
    }
    return {
      ok: true,
      status: resp.status,
      unauthorized: false,
      loadDurationMs: elapsed,
      data: body as ReplayTimelineResponse,
    }
  } catch (err) {
    const elapsed = Math.round((typeof performance !== 'undefined' ? performance.now() : Date.now()) - startedAt)
    return {
      ok: false,
      status: 0,
      unauthorized: false,
      loadDurationMs: elapsed,
      errorMessage: err instanceof Error ? err.message : '网络异常，无法读取任务时间轴',
    }
  }
}

/**
 * DTS 自身点击埋点：浏览器仅发轻量 GET，网关用已验签会话用户名异步批量写入 SYS 任务日志表。
 * 失败静默吞掉，绝不阻塞任何 UI 交互。
 */
export function sendDtsClickTelemetry(params: {
  action: DtsTelemetryAction
  taskId?: string
  projectId?: string
  regionId?: string
  detail?: string
}): void {
  try {
    const qs = new URLSearchParams()
    qs.set('action', params.action)
    if (params.taskId?.trim()) qs.set('taskId', params.taskId.trim())
    if (params.projectId?.trim()) qs.set('projectId', params.projectId.trim())
    if (params.regionId?.trim()) qs.set('regionId', params.regionId.trim())
    if (params.detail?.trim()) qs.set('detail', params.detail.trim().slice(0, 140))
    const url = `${REPLAY_API_PREFIX}/telemetry?${qs.toString()}`
    assertReplayRequestAllowed('GET', url)
    void fetch(url, { method: 'GET', credentials: 'include', keepalive: true }).catch(() => undefined)
  } catch {
    // 非阻塞审计埋点，绝不影响主交互
  }
}
