const API_BASE = (import.meta.env.VITE_API_BASE || '/api/v1').replace(/\/$/, '')

export class ApiError extends Error {
  constructor(
    message: string,
    readonly status: number,
    readonly traceId: string,
    /** 后端错误码，如 STATE_CONFLICT；无法解析时为空串 */
    readonly code: string = '',
    /** 后端错误体原文（开发排障用） */
    readonly details: unknown = undefined,
  ) {
    super(message)
    this.name = 'ApiError'
  }
}

function traceId(): string {
  return crypto.randomUUID()
}

/** 解析后端统一错误体 { code, message, traceId, details, timestamp }，失败时回退通用文案 */
async function buildError(response: Response, requestTraceId: string): Promise<ApiError> {
  const headerTraceId = response.headers.get('X-Trace-Id') ?? requestTraceId
  const fallback = `请求失败：HTTP ${response.status}`
  try {
    const raw = await response.text()
    if (!raw) return new ApiError(fallback, response.status, headerTraceId)
    const body = JSON.parse(raw) as { code?: string; message?: string; traceId?: string; details?: unknown }
    const message = typeof body.message === 'string' && body.message.trim() ? body.message : fallback
    return new ApiError(message, response.status, body.traceId || headerTraceId, body.code || '', body.details)
  } catch {
    return new ApiError(fallback, response.status, headerTraceId)
  }
}

// 会话级 CSRF 缓存：写请求不再逐次预检 /auth/me；401/403 时失效并在下次写请求重新获取
let csrfToken: string | null = null
let csrfInflight: Promise<string> | null = null

function invalidateCsrf():void { csrfToken = null; csrfInflight = null }

async function loadCsrfToken(): Promise<string> {
  if (csrfToken !== null) return csrfToken
  if (!csrfInflight) {
    const controller = new AbortController()
    const timeout = window.setTimeout(() => controller.abort(), 8_000)
    csrfInflight = fetch(`${API_BASE}/auth/me`, { credentials:'same-origin', cache:'no-store', signal:controller.signal })
      .then(async (sessionResponse) => {
        if (sessionResponse.status === 401) window.dispatchEvent(new CustomEvent('scs:unauthenticated'))
        if (!sessionResponse.ok) throw await buildError(sessionResponse, traceId())
        const session = await sessionResponse.json() as { csrfToken?: string }
        csrfToken = typeof session.csrfToken === 'string' ? session.csrfToken : ''
        return csrfToken
      })
      .finally(() => {
        window.clearTimeout(timeout)
        csrfInflight = null
      })
  }
  return csrfInflight
}

/** 合并调用方传入的取消信号与请求超时信号；环境不支持 AbortSignal.any 时退化为仅超时信号 */
function mergeSignal(external: AbortSignal | null | undefined, timeoutSignal: AbortSignal): AbortSignal {
  const anyAbort = AbortSignal as { any?: (signals: AbortSignal[]) => AbortSignal }
  return external && anyAbort.any ? anyAbort.any([external, timeoutSignal]) : timeoutSignal
}

export type ApiRequestInit = RequestInit & { timeoutMs?: number }

export async function apiRequest<T>(path: string, init: ApiRequestInit = {},
  read: (response: Response) => Promise<T> = response => response.json()): Promise<T> {
  const { timeoutMs, ...fetchInit } = init
  const effectiveTimeout = typeof timeoutMs === 'number' && timeoutMs > 0 ? timeoutMs : 8_000
  const controller = new AbortController()
  const timeout = window.setTimeout(() => controller.abort(), effectiveTimeout)
  const requestTraceId = traceId()
  const headers = new Headers(fetchInit.headers)
  if (!headers.has('Accept')) headers.set('Accept', 'application/json')
  headers.set('X-Trace-Id', requestTraceId)
  if (typeof fetchInit.body === 'string' && !headers.has('Content-Type')) {
    headers.set('Content-Type', 'application/json; charset=utf-8')
  }
  if (fetchInit.method && fetchInit.method !== 'GET' && !headers.has('Idempotency-Key')) headers.set('Idempotency-Key', traceId())
  // 性能计时起点（毫秒时间戳），与后端 ACCESS 日志的 traceId/startMs/endMs 对应
  const perfStartMs = Date.now()

  try {
    if (fetchInit.method && !['GET','HEAD','OPTIONS'].includes(fetchInit.method.toUpperCase())) {
      const csrf = await loadCsrfToken()
      if (csrf) headers.set('X-SCS-CSRF', csrf)
    }
    const response = await fetch(`${API_BASE}${path}`, { ...fetchInit, headers, credentials:'same-origin', signal: mergeSignal(fetchInit.signal, controller.signal) })
    if (response.status === 401 || response.status === 403) invalidateCsrf()
    if (response.status === 401) window.dispatchEvent(new CustomEvent('scs:unauthenticated'))
    if (!response.ok) throw await buildError(response, requestTraceId)
    return await read(response)
  } catch (error) {
    // AbortError（超时）与网络错误包装为统一 ApiError，调用方只需 catch ApiError
    if (error instanceof ApiError) {
      if (import.meta.env.DEV) console.warn(`[api] ${init.method || 'GET'} ${path} -> ${error.status} ${error.code || ''} traceId=${error.traceId}`)
      throw error
    }
    const aborted = error instanceof DOMException && error.name === 'AbortError'
    throw new ApiError(aborted ? '请求超时，请稍后重试' : '网络异常，无法连接服务', 0, requestTraceId, aborted ? 'TIMEOUT' : 'NETWORK_ERROR')
  } finally {
    window.clearTimeout(timeout)
    if (import.meta.env.DEV) {
      const perfEndMs = Date.now()
      console.debug(`[perf] http ${init.method || 'GET'} ${path} traceId=${requestTraceId} startMs=${perfStartMs} endMs=${perfEndMs} durationMs=${perfEndMs - perfStartMs}`)
    }
  }
}

export const postJson = <T>(path: string, body: unknown = {}, options: { timeoutMs?: number } = {}) =>
  apiRequest<T>(path, { method: 'POST', body: JSON.stringify(body), ...options })

export const putJson = <T>(path: string, body: unknown = {}) =>
  apiRequest<T>(path, { method: 'PUT', body: JSON.stringify(body) })

export const alertPhotoUrl = (eventId: string, photoId: string) =>
  API_BASE + '/alerts/' + encodeURIComponent(eventId) + '/photos/' + encodeURIComponent(photoId)
