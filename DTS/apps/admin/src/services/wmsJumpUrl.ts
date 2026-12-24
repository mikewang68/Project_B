/**
 * WMS-EX13（SYS-I-14）三维点击跳 WMS 深链构造（纯函数、零运行时依赖）。
 *
 * 2026-12-24 与 WMS 负责人周绪敬最终书面定稿口径（HAProxy 已放行 /inventory、/silos、/spans）：
 * - 筒仓：/silos?locationCode=SILO-xx&from=dts
 * - 钢材跨：/spans?locationCode=REBAR-BAY-xx&from=dts
 * - 无目标编码回退：/inventory?from=dts
 * - 参数规则：locationCode（有值时）、from=dts，可选 batchNo、exceptionId、taskId；绝不携带任何 token/凭据。
 */
export function buildWmsLocationUrl(
  baseUrl: string,
  targetId?: string,
  batchNo?: string,
  opts?: { exceptionId?: string; taskId?: string },
): string {
  try {
    const origin =
      typeof window !== 'undefined' && window.location?.origin
        ? window.location.origin
        : 'https://wms.bpoc.internal'
    const u = new URL(baseUrl || 'https://wms.bpoc.internal/', origin)
    const basePath = u.pathname.replace(/\/+$/, '')
    u.pathname = ''
    u.search = ''
    u.hash = ''

    let locCode = (targetId || '').trim()
    if (locCode.startsWith('BC-')) locCode = locCode.replace('BC-', 'REBAR-BAY-')
    // 现场别名 A01..A20 / B01..B20 归一为正式 SILO-01..40（奇 A 偶 B）
    const aliasMatch = locCode.match(/^([AB])(\d{1,2})$/i)
    if (aliasMatch) {
      const col = Number(aliasMatch[2])
      if (col >= 1 && col <= 20) {
        locCode = `SILO-${String(aliasMatch[1].toUpperCase() === 'A' ? col * 2 - 1 : col * 2).padStart(2, '0')}`
      }
    }
    // 钢材跨别名 STEEL-BAY-xx 归一为 REBAR-BAY-xx
    if (/^STEEL-BAY-\d{1,2}$/i.test(locCode)) {
      locCode = 'REBAR-BAY-' + locCode.split('-')[2].padStart(2, '0')
    }

    const b = (batchNo || '').trim()
    const exId = (opts?.exceptionId || '').trim()
    const tid = (opts?.taskId || '').trim()

    const targetPath = locCode.startsWith('REBAR-BAY-')
      ? '/spans'
      : locCode.startsWith('SILO-')
        ? '/silos'
        : '/inventory'

    const params = new URLSearchParams()
    if (locCode) params.set('locationCode', locCode)
    params.set('from', 'dts')
    if (b) params.set('batchNo', b)
    if (exId) params.set('exceptionId', exId)
    if (tid) params.set('taskId', tid)

    u.pathname = targetPath
    u.search = params.toString()
    return u.href
  } catch {
    return baseUrl
  }
}
