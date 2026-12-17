const storageKey = 'scs.dts-alert-return'

export function dtsAlertQuery(query: Record<string, unknown>): Record<string, string> | undefined {
  if (query.source !== 'dts' || typeof query.eventId !== 'string'
      || !query.eventId.trim() || query.eventId.length > 128) return

  const result: Record<string, string> = { eventId: query.eventId, source: 'dts' }
  for (const key of ['taskId', 'traceId']) {
    const value = query[key]
    if (typeof value === 'string' && value.length <= 256) result[key] = value
  }
  return result
}

export function rememberDtsAlertReturn(query: Record<string, string>): void {
  try {
    sessionStorage.setItem(storageKey, JSON.stringify(query))
  } catch {
    // The SSO entry is still usable when the browser blocks session storage.
  }
}

export function takeDtsAlertReturn(): Record<string, string> | undefined {
  try {
    const pending = sessionStorage.getItem(storageKey)
    sessionStorage.removeItem(storageKey)
    const query = pending ? JSON.parse(pending) : null
    return query && typeof query === 'object' ? dtsAlertQuery(query) : undefined
  } catch {
    return undefined
  }
}
