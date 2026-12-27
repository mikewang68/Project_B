/**
 * 媒体资源（AI 抓拍图 snapshotUrl、视频流 streamUrl）协议与同源白名单校验（P2-07）。
 *
 * 采用现代 Web Origin API（`Origin.from().isSameOrigin()`）结合 `new URL()` 兜底校验，
 * 严禁使用易被子域/前缀绕过的 `startsWith('https://...')` 字符串匹配。
 */

interface WebOriginInstance {
  readonly opaque: boolean
  isSameOrigin(other: WebOriginInstance): boolean
}

interface WebOriginConstructor {
  from(value: unknown): WebOriginInstance
}

function getOriginApi(): WebOriginConstructor | null {
  const candidate = (globalThis as unknown as { Origin?: WebOriginConstructor }).Origin
  return candidate && typeof candidate.from === 'function' ? candidate : null
}

function resolveDefaultOrigin(overrideOrigin?: string): string {
  if (overrideOrigin && overrideOrigin !== 'null') {
    return overrideOrigin
  }
  if (typeof window !== 'undefined' && window.location?.origin && window.location.origin !== 'null') {
    return window.location.origin
  }
  return 'https://scs.bpoc.internal'
}

export function isSameOriginUrl(candidateUrl: string, trustedOriginUrl: string): boolean {
  try {
    const originApi = getOriginApi()
    if (originApi) {
      return originApi.from(candidateUrl).isSameOrigin(originApi.from(trustedOriginUrl))
    }
    const candidate = new URL(candidateUrl)
    const trusted = new URL(trustedOriginUrl)
    return candidate.origin !== 'null' && candidate.origin === trusted.origin
  } catch {
    return false
  }
}

function hasUnsafeRawChars(value: string): boolean {
  if (!value || value.startsWith('//') || value.includes('\\') || value.includes('..')) {
    return true
  }
  for (let i = 0; i < value.length; i++) {
    const code = value.charCodeAt(i)
    if (code <= 0x1f || code === 0x7f) {
      return true
    }
  }
  return false
}

/**
 * 校验 AI 抓拍图地址：仅允许同源相对路径（如 `/api/v1/ai-events/snapshots/...`、`/demo-evidence/...`）
 * 或严格同源且不含内嵌账密的 http(s) 地址；拒绝跨站外链信标、`javascript:`、`data:`、`file:`、`//` 等。
 */
export function sanitizeSnapshotUrl(
  raw: string | null | undefined,
  currentOrigin?: string,
): string | undefined {
  if (typeof raw !== 'string') return undefined
  const trimmed = raw.trim()
  if (!trimmed || hasUnsafeRawChars(trimmed)) return undefined

  const baseOrigin = resolveDefaultOrigin(currentOrigin)
  try {
    if (trimmed.startsWith('/')) {
      const resolved = new URL(trimmed, baseOrigin)
      if (resolved.username || resolved.password) return undefined
      return isSameOriginUrl(resolved.href, baseOrigin) ? trimmed : undefined
    }
    const parsed = new URL(trimmed)
    if (parsed.username || parsed.password) return undefined
    if (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') return undefined
    return isSameOriginUrl(parsed.href, baseOrigin) ? trimmed : undefined
  } catch {
    return undefined
  }
}

/**
 * 校验视频流地址：仅允许同源 `/api/` 相对路径、或不含账密的 `https://` / `wss://`
 * （以及本地回环开发态同源 `http://localhost` / `http://127.0.0.1`）。
 */
export function sanitizeStreamUrl(
  raw: string | null | undefined,
  currentOrigin?: string,
): string | undefined {
  if (typeof raw !== 'string') return undefined
  const trimmed = raw.trim()
  if (!trimmed || hasUnsafeRawChars(trimmed)) return undefined

  const baseOrigin = resolveDefaultOrigin(currentOrigin)
  try {
    if (trimmed.startsWith('/api/')) {
      const resolved = new URL(trimmed, baseOrigin)
      if (resolved.username || resolved.password) return undefined
      return isSameOriginUrl(resolved.href, baseOrigin) ? trimmed : undefined
    }
    if (trimmed.startsWith('/')) {
      return undefined
    }
    const parsed = new URL(trimmed)
    if (parsed.origin === 'null' || parsed.username || parsed.password || !parsed.hostname) {
      return undefined
    }
    if (parsed.protocol === 'https:' || parsed.protocol === 'wss:') {
      return trimmed
    }
    if (
      (parsed.protocol === 'http:' || parsed.protocol === 'ws:')
      && (isSameOriginUrl(parsed.href, baseOrigin)
        || parsed.hostname === 'localhost'
        || parsed.hostname === '127.0.0.1')
    ) {
      return trimmed
    }
    return undefined
  } catch {
    return undefined
  }
}
