import { describe, expect, it } from 'vitest'
import { nativeEntryUrl } from './entry'
const paths = ['/', '/inventory', '/stockin', '/system/users', '/:pathMatch(.*)*']
describe('registered entry routing', () => {
  it('opens the requested function instead of the dashboard', () => {
    expect(nativeEntryUrl('/inventory', '?keyword=A', '', paths)).toBe('/#/inventory?keyword=A')
    expect(nativeEntryUrl('/system/users', '', '', paths)).toBe('/#/system/users')
  })
  it('preserves a database-configured module prefix', () => {
    expect(nativeEntryUrl('/warehouse/stockin', '', '', paths)).toBe('/warehouse/#/stockin')
    expect(nativeEntryUrl('/warehouse/', '', '', paths)).toBeNull()
  })
  it('retains old hash links and sends unknown routes to the native missing page', () => {
    expect(nativeEntryUrl('/', '', '#/stockin', paths)).toBeNull()
    expect(nativeEntryUrl('/unknown', '', '', paths)).toBe('/#/unknown')
  })
  it('cannot turn an unusual leading slash into a cross-origin destination', () => {
    const value = nativeEntryUrl('//untrusted.example/stockin', '', '', paths)
    expect(value).toBe('/untrusted.example/#/stockin')
  })
  it('routes DTS root or unavailable panel deep links cleanly into hash /inventory without dropping query', () => {
    expect(nativeEntryUrl('/', '?locationCode=SILO-01&batchNo=B1&from=dts', '', paths))
      .toBe('/#/inventory?locationCode=SILO-01&batchNo=B1&from=dts')
    expect(nativeEntryUrl('/warehouse/', '?locationCode=REBAR-BAY-03&from=dts', '', paths))
      .toBe('/warehouse/#/inventory?locationCode=REBAR-BAY-03&from=dts')
    expect(nativeEntryUrl('/silos', '?locationCode=SILO-01&from=dts', '', paths))
      .toBe('/#/inventory?locationCode=SILO-01&from=dts')
    expect(nativeEntryUrl('/inventory', '?tab=balances&locationCode=SILO-01&from=dts', '', paths))
      .toBe('/#/inventory?tab=balances&locationCode=SILO-01&from=dts')
  })
  it('routes DTS /silos and /spans deep links directly to panel routes when registered', () => {
    const sharedPaths = ['/', '/inventory', '/silos', '/spans', '/stockin', '/:pathMatch(.*)*']
    expect(nativeEntryUrl('/silos', '?locationCode=SILO-01&from=dts', '', sharedPaths))
      .toBe('/#/silos?locationCode=SILO-01&from=dts')
    expect(nativeEntryUrl('/spans', '?locationCode=REBAR-BAY-03&from=dts', '', sharedPaths))
      .toBe('/#/spans?locationCode=REBAR-BAY-03&from=dts')
    expect(nativeEntryUrl('/warehouse/silos', '?locationCode=SILO-21&from=dts', '', sharedPaths))
      .toBe('/warehouse/#/silos?locationCode=SILO-21&from=dts')
  })
})
