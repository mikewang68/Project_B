/**
 * WMS-EX13（SYS-I-14）三维点击跳 WMS 库存中心深链构造（纯函数、零运行时依赖）。
 *
 * 2026-12-24 与 WMS 负责人周绪敬书面定稿口径：
 * - 统一落到 hash 路由 /#/inventory（共享版 VITE_WMS_SHARED=1 隐藏 /silos 与 /spans，跳旧路径会 404）：
 *   - 筒仓 / 通用库位 / 无批次钢材跨：/#/inventory?tab=balances&locationCode=...&from=dts
 *   - 钢材跨且携带批次号（直达钢材定位组件并自动触发查询）：/#/inventory?tab=steel&locationCode=REBAR-BAY-...&batchNo=...&from=dts
 * - 参数规则：locationCode、batchNo（有值才带）、from=dts、可选 exceptionId、taskId；绝不携带任何 token/凭据。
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
    u.pathname = basePath && !basePath.endsWith('/inventory') ? basePath : ''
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

    const tab = locCode.startsWith('REBAR-BAY-') && b ? 'steel' : 'balances'

    const params = new URLSearchParams()
    params.set('tab', tab)
    if (locCode) params.set('locationCode', locCode)
    if (b) params.set('batchNo', b)
    params.set('from', 'dts')
    if (exId) params.set('exceptionId', exId)
    if (tid) params.set('taskId', tid)

    u.hash = `/inventory?${params.toString()}`
    return u.href
  } catch {
    return baseUrl
  }
}
