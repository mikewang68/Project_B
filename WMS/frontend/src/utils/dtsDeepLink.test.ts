import { describe, expect, it } from 'vitest'
import {
  locationMatchTokens,
  matchesLocationAndBatch,
  parseDtsQuery,
  resolveInventoryTab,
} from './dtsDeepLink'

describe('DTS EX13 deep-link query parsing and matching', () => {
  it('parses DTS jump parameters cleanly and supports batchNo/batchCode aliases', () => {
    const ctx = parseDtsQuery({
      locationCode: 'SILO-01',
      batchNo: 'B-20261224',
      exceptionId: 'EX-001',
      taskId: 'TL-GY000101',
      warehouseCode: 'default',
      from: 'dts',
    })
    expect(ctx).toEqual({
      fromDts: true,
      locationCode: 'SILO-01',
      batchNo: 'B-20261224',
      exceptionId: 'EX-001',
      taskId: 'TL-GY000101',
      warehouseCode: 'default',
      tab: '',
    })
    expect(parseDtsQuery({ warehouse_code: 'WH-C' }).warehouseCode).toBe('WH-C')
    expect(resolveInventoryTab(ctx)).toBe('balances')
  })

  it('routes steel bay jumps with batchNo to steel tab unless tab is explicitly set', () => {
    const steelWithBatch = parseDtsQuery({ locationCode: 'REBAR-BAY-03', batchNo: 'B-STL-03', from: 'dts' })
    expect(resolveInventoryTab(steelWithBatch)).toBe('steel')

    const steelNoBatch = parseDtsQuery({ locationCode: 'REBAR-BAY-03', from: 'dts' })
    expect(resolveInventoryTab(steelNoBatch)).toBe('balances')

    const explicitBalances = parseDtsQuery({ tab: 'balances', locationCode: 'REBAR-BAY-03', batchNo: 'B-STL-03', from: 'dts' })
    expect(resolveInventoryTab(explicitBalances)).toBe('balances')
  })

  it('maps SILO-01..40 <-> A01..B20 and REBAR-BAY <-> STEEL-BAY aliases bidirectionally', () => {
    expect(locationMatchTokens('SILO-01')).toContain('A01')
    expect(locationMatchTokens('SILO-02')).toContain('B01')
    expect(locationMatchTokens('A05')).toContain('SILO-09')
    expect(locationMatchTokens('B20')).toContain('SILO-40')
    expect(locationMatchTokens('REBAR-BAY-07')).toContain('STEEL-BAY-07')
    expect(locationMatchTokens('STEEL-BAY-03')).toContain('REBAR-BAY-03')
  })

  it('filters inventory rows by location alias and batch code', () => {
    expect(matchesLocationAndBatch({ locationCode: 'SILO-01', batchCode: 'B-CEM-01' }, 'A01', 'B-CEM')).toBe(true)
    expect(matchesLocationAndBatch({ locationCode: 'SILO-02', batchCode: 'B-CEM-01' }, 'A01', '')).toBe(false)
    expect(matchesLocationAndBatch({ locationCode: 'REBAR-BAY-07', batchCode: 'R16-01' }, 'STEEL-BAY-07', 'R16-01')).toBe(true)
  })
})
