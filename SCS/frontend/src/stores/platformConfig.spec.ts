import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { usePlatformConfigStore } from './platformConfig'
import { getEffectiveConfig, getProjectDirectory } from '@/api/meta'

vi.mock('@/api/meta', () => ({
  getEffectiveConfig: vi.fn(),
  getProjectDirectory: vi.fn(),
}))

const mockedConfig = vi.mocked(getEffectiveConfig)
const mockedDirectory = vi.mocked(getProjectDirectory)

describe('usePlatformConfigStore', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
  })

  it('loads SYS effective config and IAM project directory for PROJECT_C', async () => {
    mockedConfig.mockResolvedValue({
      projectId: 'PROJECT_C',
      regionId: 'SITE_C1',
      subsystemCode: 'SCS',
      source: 'SYS',
      values: {
        'site.title': 'C项目智慧货场安全联锁',
        'monitor.refresh.intervalMs': '20000',
        'monitor.heartbeat.intervalMs': '4000',
        'monitor.request.slowThresholdMs': '1500',
      },
      refreshedAt: '2026-12-23T06:00:00Z',
    })
    mockedDirectory.mockResolvedValue({
      source: 'IAM',
      activeProjectId: 'PROJECT_C',
      activeRegionId: 'SITE_C1',
      projects: [
        {
          projectId: 'PROJECT_C',
          projectName: 'C项目示范站',
          companyName: '铁运C',
          status: 'ACTIVE',
          regions: [
            { projectId: 'PROJECT_C', regionId: 'SITE_C1', regionName: 'C站场一区', regionType: 'YARD', status: 'ACTIVE' },
          ],
        },
      ],
    })

    const store = usePlatformConfigStore()
    await store.ensureLoaded()

    expect(store.loaded).toBe(true)
    expect(store.configSource).toBe('SYS')
    expect(store.siteTitle).toBe('C项目智慧货场安全联锁')
    expect(store.refreshIntervalMs).toBe(20_000)
    expect(store.heartbeatIntervalMs).toBe(4_000)
    expect(store.slowThresholdMs).toBe(1_500)
    expect(store.resolveProjectName('PROJECT_C')).toBe('C项目示范站')
    expect(store.resolveRegionName('PROJECT_C', 'SITE_C1')).toBe('C站场一区')

    store.reset()
    expect(store.loaded).toBe(false)
    expect(store.siteTitle).toBe('')
    expect(store.refreshIntervalMs).toBe(15_000)
  })

  it('falls back safely when SYS and IAM endpoints fail', async () => {
    mockedConfig.mockRejectedValue(new Error('HTTP 503'))
    mockedDirectory.mockRejectedValue(new Error('HTTP 503'))

    const store = usePlatformConfigStore()
    await store.ensureLoaded()

    expect(store.loaded).toBe(true)
    expect(store.siteTitle).toBe('')
    expect(store.refreshIntervalMs).toBe(15_000)
    expect(store.heartbeatIntervalMs).toBe(5_000)
    expect(store.slowThresholdMs).toBe(3_000)
    expect(store.resolveProjectName('PROJECT_C')).toBe('PROJECT_C')
  })
})
