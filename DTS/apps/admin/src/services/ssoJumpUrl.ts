/**
 * 跨子系统跳转统一走对方 SSO 免登入口（/sso/start）。
 * - page：已通过 IAM 授权的菜单 key（避免对方导航树未配置细分菜单 key 导致 403）
 * - next：同源相对路径深链（EdgeBridge deep_link_next 校验，严禁携带 token/ticket 等凭据参数）
 */
export function buildSsoStartUrl(baseUrl: string, page: string, nextPath?: string, defaultOrigin = 'https://wms.bpoc.internal'): string {
  try {
    const fallbackOrigin =
      typeof window !== 'undefined' && window.location?.origin ? window.location.origin : defaultOrigin
    const u = new URL(baseUrl || defaultOrigin, fallbackOrigin)
    const params = new URLSearchParams()
    params.set('page', page)
    if (nextPath && nextPath.startsWith('/') && !nextPath.startsWith('//')) {
      params.set('next', nextPath)
    }
    return `${u.origin}/sso/start?${params.toString()}`
  } catch {
    return `${defaultOrigin}/sso/start?page=${encodeURIComponent(page)}`
  }
}
