import { describe, expect, it } from 'vitest'
import { alarm, siloStatus, tone, type Place } from './board'

function makeSilo(overrides: Partial<Place> = {}): Place {
  return {
    id: 1,
    code: 'SILO-01',
    pos: 1,
    kind: 'SILO',
    area: 'WA-BULK-01',
    isolated: false,
    enabled: true,
    locked: false,
    limitKg: 3000000,
    phase: 1,
    scenario: 'UNBOUND',
    updated: '1700000000000',
    lots: [],
    ...overrides
  }
}

describe('live-mode UNBOUND silo status', () => {
  it('shows 空仓/正常/满仓 from book stock without triggering sensor-missing alarms', () => {
    const empty = makeSilo()
    expect(siloStatus(empty)).toBe('空仓')
    expect(alarm(empty)).toBe(false)
    expect(tone(empty)).toBe('gray')

    const stocked = makeSilo({
      lots: [{ code: 'CEM', name: '水泥', spec: 'P.O 42.5', batch: 'B1', available: 1200, frozen: 0, allocated: 0, labels: [] }]
    })
    expect(siloStatus(stocked)).toBe('正常')
    expect(alarm(stocked)).toBe(false)
    expect(tone(stocked)).toBe('green')

    const full = makeSilo({
      lots: [{ code: 'CEM', name: '水泥', spec: 'P.O 42.5', batch: 'B1', available: 3000, frozen: 0, allocated: 0, labels: [] }]
    })
    expect(siloStatus(full)).toBe('满仓')
    expect(alarm(full)).toBe(false)
    expect(tone(full)).toBe('amber')
  })

  it('still surfaces real fault or disabled status when present', () => {
    const fault = makeSilo({ scenario: 'FAULT' })
    expect(siloStatus(fault)).toBe('设备故障')
    expect(alarm(fault)).toBe(true)
    expect(tone(fault)).toBe('red')

    const stopped = makeSilo({ enabled: false, scenario: 'STOP' })
    expect(siloStatus(stopped)).toBe('停用')
    expect(alarm(stopped)).toBe(false)
    expect(tone(stopped)).toBe('red')
  })
})
