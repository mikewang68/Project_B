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

  it('从 SYS 动态解析碰撞三级阈值，倒挂或非法值回退默认 10/6/3', () => {
    const store = usePlatformConfigStore()
    store.applyEffectiveConfig({
      projectId: 'PROJECT_C', regionId: 'SITE_C1', subsystemCode: 'SCS', source: 'SYS',
      values: {
        'collision.distance.warningThresholdM': '15',
        'collision.distance.severeThresholdM': '8',
        'collision.distance.urgentThresholdM': '4',
      },
      refreshedAt: '2026-12-25T02:00:00Z',
    })
    expect(store.collisionThresholds).toEqual({ warning: 15, severe: 8, urgent: 4 })
    expect(store.fmtThreshold(15)).toBe('15m')
    expect(store.fmtThreshold(8.5)).toBe('8.5m')

    store.applyEffectiveConfig({
      projectId: 'PROJECT_C', regionId: 'SITE_C1', subsystemCode: 'SCS', source: 'SYS',
      values: {
        'collision.distance.warningThresholdM': '4',
        'collision.distance.severeThresholdM': '8',
        'collision.distance.urgentThresholdM': '5',
      },
      refreshedAt: '2026-12-25T02:01:00Z',
    })
    expect(store.collisionThresholds).toEqual({ warning: 10, severe: 6, urgent: 3 })
  })

  it('优先读取带 scs. 前缀的防碰撞阈值与推送最低级别，空值时平滑回退旧键', () => {
    const store = usePlatformConfigStore()
    store.applyEffectiveConfig({
      projectId: 'PROJECT_B', regionId: 'SHEN_TIE', subsystemCode: 'SCS', source: 'SYS',
      values: {
        'scs.collision.distance.warningThresholdM': '14',
        'scs.collision.distance.severeThresholdM': '7.5',
        'scs.collision.distance.urgentThresholdM': '3.5',
        'collision.distance.warningThresholdM': '11',
        'collision.distance.severeThresholdM': '6',
        'collision.distance.urgentThresholdM': '3',
        'scs.alarm.pushMinLevel': 'SERIOUS',
        'scs.dts.pushMinLevel': 'URGENT',
      },
      refreshedAt: '2026-12-25T15:00:00Z',
      configVersion: 1794677211000,
    })
    expect(store.collisionThresholds).toEqual({ warning: 14, severe: 7.5, urgent: 3.5 })
    expect(store.alarmPushMinLevel).toBe('SERIOUS')
    expect(store.dtsPushMinLevel).toBe('CRITICAL')

    // scs.* 为空白时回退旧键，非法推送级别回退 WARNING
    store.applyEffectiveConfig({
      projectId: 'PROJECT_B', regionId: 'SHEN_TIE', subsystemCode: 'SCS', source: 'SYS',
      values: {
        'scs.collision.distance.warningThresholdM': '  ',
        'collision.distance.warningThresholdM': '12',
        'collision.distance.severeThresholdM': '7',
        'collision.distance.urgentThresholdM': '2.5',
        'scs.alarm.pushMinLevel': 'INVALID_VAL',
      },
      refreshedAt: '2026-12-25T15:01:00Z',
    })
    expect(store.collisionThresholds).toEqual({ warning: 12, severe: 7, urgent: 2.5 })
    expect(store.alarmPushMinLevel).toBe('WARNING')
    expect(store.dtsPushMinLevel).toBe('WARNING')
  })
})
