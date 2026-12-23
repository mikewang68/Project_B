import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { getDictionaries, getEffectiveConfig, getProjectDirectory, getProjectRegions } from './meta'

function mockFetchOnce(payload: unknown): void {
  const response = {
    ok: true,
    status: 200,
    headers: new Headers({ 'X-Trace-Id': 'trace-xyz' }),
    json: vi.fn(async () => payload),
    text: vi.fn(async () => JSON.stringify(payload)),
  } as unknown as Response
  globalThis.fetch = vi.fn(async () => response) as unknown as typeof fetch
}

describe('meta api client', () => {
  beforeEach(() => {
    globalThis.crypto.randomUUID = vi.fn(() => 'trace-1') as unknown as typeof crypto.randomUUID
  })

  afterEach(() => vi.restoreAllMocks())

  it('gets all dictionaries from the exact backend path', async () => {
    mockFetchOnce({ areas: [], teams: [], assignees: [] })
    await getDictionaries()

    const call = (globalThis.fetch as ReturnType<typeof vi.fn>).mock.calls[0]!
    expect(String(call[0])).toBe('/api/v1/meta/dictionaries')
    expect(call[1]?.method ?? 'GET').toBe('GET')
  })

  it('passes comma-separated dictionary keys', async () => {
    mockFetchOnce({ assignees: [] })
    await getDictionaries(['teams', 'assignees'])

    const call = (globalThis.fetch as ReturnType<typeof vi.fn>).mock.calls[0]!
    expect(String(call[0])).toBe('/api/v1/meta/dictionaries?keys=teams%2Cassignees')
  })

  it('fetches effective SYS config with optional project and region params', async () => {
    mockFetchOnce({
      projectId: 'PROJECT_C',
      regionId: 'SITE_C1',
      subsystemCode: 'SCS',
      source: 'SYS',
      values: { 'site.title': 'C项目安全联锁' },
      refreshedAt: '2026-12-23T06:00:00Z',
    })
    const res = await getEffectiveConfig({ projectId: 'PROJECT_C', regionId: 'SITE_C1' })
    const call = (globalThis.fetch as ReturnType<typeof vi.fn>).mock.calls[0]!
    expect(String(call[0])).toBe('/api/v1/meta/effective-config?projectId=PROJECT_C&regionId=SITE_C1')
    expect(res.values['site.title']).toBe('C项目安全联锁')
  })

  it('fetches dynamic project directory and project regions', async () => {
    mockFetchOnce({
      source: 'IAM',
      activeProjectId: 'PROJECT_C',
      activeRegionId: 'SITE_C1',
      projects: [{ projectId: 'PROJECT_C', projectName: 'C项目', companyName: '', status: 'ACTIVE', regions: [] }],
    })
    await getProjectDirectory()
    expect(String((globalThis.fetch as ReturnType<typeof vi.fn>).mock.calls[0]![0])).toBe('/api/v1/meta/projects')

    mockFetchOnce([{ projectId: 'PROJECT_C', regionId: 'SITE_C1', regionName: 'C站场一区', regionType: 'YARD', status: 'ACTIVE' }])
    await getProjectRegions('PROJECT_C')
    expect(String((globalThis.fetch as ReturnType<typeof vi.fn>).mock.calls[0]![0])).toBe('/api/v1/meta/projects/PROJECT_C/regions')
  })
})
