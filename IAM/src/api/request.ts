/**
 * 统一 REST 请求客户端（fetch 实现，无额外依赖）。
 * - baseURL：VITE_API_BASE_URL，默认 /api/v1（dev 由 Vite 代理到后端）
 * - 鉴权：Bearer JWT，token 存 localStorage（仅保留 token，业务数据不再落本地）
 * - 响应约定：后端统一返回 { code, message, data }，code === 0 为成功
 * - 401：清除 token 并派发 app:unauthorized 事件，由路由/登录页处理
 */

export class ApiError extends Error {
  status: number
  code: number

  constructor(status: number, code: number, message: string) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.code = code
  }
}

interface RequestOptions {
  method?: 'GET' | 'POST' | 'PUT' | 'DELETE'
  body?: unknown
  query?: Record<string, string | number | undefined | null>
  /** 直接返回原始 Response（如下载文件），不走统一信封解析 */
  headers?: Record<string, string>
  raw?: boolean
  /** 跳过写请求前的 CSRF 预检（仅用于公开登录等尚无会话的请求） */
  skipCsrf?: boolean
}

export interface ApiClientOptions {
  /** localStorage 中保存 token 的键 */
  tokenKey: string
  /** 服务前缀，如 iam / sys */
  prefix: string
}

export interface ApiClient {
  request: <T>(path: string, options?: RequestOptions) => Promise<T>
  getToken: () => string | null
  setToken: (token: string) => void
  clearToken: () => void
}

export function createClient(options: ApiClientOptions): ApiClient {
  const { tokenKey, prefix } = options

  const getToken = () => localStorage.getItem(tokenKey)
  const setToken = (token: string) => localStorage.setItem(tokenKey, token)
  const clearToken = () => localStorage.removeItem(tokenKey)

  const baseUrl = () =>
    `${((import.meta.env.VITE_API_BASE_URL as string) || '/api/v1').replace(/\/$/, '')}/${prefix}`

  async function request<T>(path: string, opts: RequestOptions = {}): Promise<T> {
    const method = opts.method || 'GET'
    let url = baseUrl() + path
    if (opts.query) {
      const usp = new URLSearchParams()
      for (const [k, v] of Object.entries(opts.query)) {
        if (v !== undefined && v !== null && v !== '') usp.append(k, String(v))
      }
      const qs = usp.toString()
      if (qs) url += `?${qs}`
    }

    const headers: Record<string, string> = { Accept: 'application/json', ...opts.headers }
    const token = getToken()
    if (token) headers.Authorization = `Bearer ${token}`
    if (!opts.skipCsrf && !['GET', 'HEAD', 'OPTIONS'].includes(method) && path !== '/auth/login') {
      const csrfResponse = await fetch(baseUrl() + '/auth/sso/csrf', { credentials: 'same-origin', cache: 'no-store',
        headers: token ? { Authorization: `Bearer ${token}` } : undefined })
      if (!csrfResponse.ok) throw new ApiError(csrfResponse.status, csrfResponse.status, '无法核验登录会话')
      const csrfBody = await csrfResponse.json()
      if (csrfBody.data?.csrfToken) headers['X-IAM-CSRF'] = csrfBody.data.csrfToken
    }
    if (opts.body !== undefined) headers['Content-Type'] = 'application/json'

    let resp: Response
    try {
      resp = await fetch(url, {
        method,
        credentials: 'same-origin',
        headers,
        body: opts.body !== undefined ? JSON.stringify(opts.body) : undefined,
      })
    } catch (networkError) {
      throw new ApiError(0, 0, '无法连接后端服务，请确认后端已启动')
    }

    if (opts.raw) {
      if (!resp.ok) {
        throw new ApiError(resp.status, resp.status, `请求失败（${resp.status}）`)
      }
      return resp as unknown as T
    }

    let payload: { code?: number; message?: string; data?: unknown } = {}
    const text = await resp.text()
    if (text) {
      try {
        payload = JSON.parse(text)
      } catch {
        throw new ApiError(resp.status, 502, '认证/API 返回非 JSON，请检查后端路由是否回退为 HTML 首页')
      }
    }

    if (resp.status === 401) {
      clearToken()
      window.dispatchEvent(new CustomEvent('app:unauthorized'))
      throw new ApiError(401, 401, payload.message || '未登录或登录已过期')
    }
    if (!resp.headers.get('content-type')?.includes('application/json') || payload.code === undefined)
      throw new ApiError(resp.status, 502, 'API 响应格式错误，请确认已连接真实 IAM 后端')
    if (!resp.ok || (payload.code !== undefined && payload.code !== 0)) {
      const status = resp.status
      throw new ApiError(status, payload.code ?? status, payload.message || `请求失败（${status}）`)
    }
    return payload.data as T
  }

  return { request, getToken, setToken, clearToken }
}
