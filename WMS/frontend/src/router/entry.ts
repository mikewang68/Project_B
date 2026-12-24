/** Translate registered clean deep links into the native hash router, preserving the module prefix. */
export function nativeEntryUrl(pathname: string, search: string, hash: string, paths: string[]): string | null {
  if (hash.startsWith('#/')) return null
  const params = new URLSearchParams(search)
  const isDtsDeepLink = params.get('from')?.toLowerCase() === 'dts'
    || params.has('locationCode') || params.has('exceptionId') || params.has('taskId')

  if (pathname.endsWith('/')) {
    if (!isDtsDeepLink || !paths.includes('/inventory')) return null
    const base = pathname.replace(/^\/+/, '/')
    return base + '#/inventory' + search
  }

  const route = paths.filter(path => path !== '/' && !path.includes(':'))
    .sort((a, b) => b.length - a.length)
    .find(path => pathname === path || pathname.endsWith(path))
  if (!route) {
    if (isDtsDeepLink && paths.includes('/inventory') && (/\/(?:silos|spans)$/.test(pathname))) {
      const prefix = pathname.replace(/\/(?:silos|spans)$/, '').replace(/^\/+/, '/')
      return (prefix ? prefix.replace(/\/+$/, '') + '/' : '/') + '#/inventory' + search
    }
    return '/#' + pathname + search
  }
  const prefix = pathname.slice(0, -route.length).replace(/^\/+/, '/')
  return (prefix ? prefix.replace(/\/+$/, '') + '/' : '/') + '#' + route + search
}
