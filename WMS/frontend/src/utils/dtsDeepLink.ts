export interface DtsDeepLinkContext {
  fromDts: boolean
  locationCode: string
  batchNo: string
  exceptionId: string
  taskId: string
  warehouseCode: string
  tab: string
}

const VALID_TABS = new Set(['balances', 'steel', 'counts', 'transactions', 'warnings', 'replenishment', 'serials'])

function firstQueryValue(value: unknown): string {
  if (Array.isArray(value)) return firstQueryValue(value[0])
  return typeof value === 'string' ? value.trim() : ''
}

export function parseDtsQuery(query: Record<string, unknown>): DtsDeepLinkContext {
  const from = firstQueryValue(query.from).toLowerCase()
  const locationCode = firstQueryValue(query.locationCode) || firstQueryValue(query.location_code)
  const batchNo = firstQueryValue(query.batchNo) || firstQueryValue(query.batchCode) || firstQueryValue(query.batch_code)
  const exceptionId = firstQueryValue(query.exceptionId) || firstQueryValue(query.exception_id)
  const taskId = firstQueryValue(query.taskId) || firstQueryValue(query.task_id)
  const warehouseCode = firstQueryValue(query.warehouseCode) || firstQueryValue(query.warehouse_code)
  const rawTab = firstQueryValue(query.tab).toLowerCase()
  const tab = VALID_TABS.has(rawTab) ? rawTab : ''
  return {
    fromDts: from === 'dts',
    locationCode,
    batchNo,
    exceptionId,
    taskId,
    warehouseCode,
    tab,
  }
}

export function isSteelBayCode(code: string): boolean {
  const upper = code.trim().toUpperCase()
  return upper.startsWith('REBAR-BAY-') || upper.startsWith('STEEL-BAY-') || /^SP-\d{2}$/.test(upper)
}

export function resolveInventoryTab(ctx: DtsDeepLinkContext): string {
  if (ctx.tab) return ctx.tab
  if (ctx.batchNo && isSteelBayCode(ctx.locationCode)) return 'steel'
  return 'balances'
}

export function locationMatchTokens(rawCode: string): string[] {
  const upper = rawCode.trim().toUpperCase()
  if (!upper) return []
  const tokens = new Set<string>([upper])

  const siloMatch = /^SILO-0*([1-9]\d*)$/.exec(upper)
  if (siloMatch) {
    const idx = Number(siloMatch[1])
    if (idx >= 1 && idx <= 40) {
      const padded = String(idx).padStart(2, '0')
      tokens.add(`SILO-${padded}`)
      const row = idx % 2 === 1 ? 'A' : 'B'
      const col = String(Math.ceil(idx / 2)).padStart(2, '0')
      tokens.add(`${row}${col}`)
    }
  }

  const abMatch = /^([AB])0*([1-9]\d*)$/.exec(upper)
  if (abMatch) {
    const row = abMatch[1]
    const col = Number(abMatch[2])
    if (col >= 1 && col <= 20) {
      const idx = row === 'A' ? col * 2 - 1 : col * 2
      tokens.add(`SILO-${String(idx).padStart(2, '0')}`)
      tokens.add(`${row}${String(col).padStart(2, '0')}`)
    }
  }

  const bayMatch = /^(?:REBAR-BAY|STEEL-BAY|SP)-0*([1-9]\d*)$/.exec(upper)
  if (bayMatch) {
    const num = String(Number(bayMatch[1])).padStart(2, '0')
    tokens.add(`REBAR-BAY-${num}`)
    tokens.add(`STEEL-BAY-${num}`)
    tokens.add(`SP-${num}`)
  }

  return Array.from(tokens)
}

export function matchesLocationAndBatch(
  row: { locationCode?: string | null; batchCode?: string | null },
  locationFilter: string,
  batchFilter: string,
): boolean {
  const loc = locationFilter.trim()
  const batch = batchFilter.trim().toUpperCase()
  if (loc) {
    const rowLoc = (row.locationCode ?? '').trim().toUpperCase()
    const candidates = locationMatchTokens(loc)
    const matched = candidates.some(token => rowLoc === token || rowLoc.includes(token))
    if (!matched) return false
  }
  if (batch) {
    const rowBatch = (row.batchCode ?? '').trim().toUpperCase()
    if (!rowBatch.includes(batch)) return false
  }
  return true
}
