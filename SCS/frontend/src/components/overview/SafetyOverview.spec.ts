import { mount, flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import SafetyOverview from './SafetyOverview.vue'
import DeviceHealth from './DeviceHealth.vue'
import SafetyStatCard from './SafetyStatCard.vue'
import { overviewApi } from '@/api/overview'
import { Clock } from '@element-plus/icons-vue'

vi.mock('@/api/overview', () => ({
  overviewApi: {
    getSummary: vi.fn(),
    getMap: vi.fn(),
    getFeed: vi.fn(),
    getTrend: vi.fn(),
    getDistribution: vi.fn(),
    getAlertDetail: vi.fn(),
  },
}))

vi.mock('@/stores/auth', () => ({ useAuthStore: () => ({ canPage: () => false }) }))
vi.mock('@/api/screen', () => ({ screenApi: { getOverview: async () => ({}) } }))
vi.mock('@/stores/live', () => ({
  useLiveStore: () => ({ onAlertEvent: () => () => undefined, onReconnected: () => () => undefined }),
}))

const statStub = {
  props: ['label', 'value'],
  template: '<div class="stat-stub" :data-label="label">{{ value }}</div>',
}
const mapStub = {
  template: '<div data-test="map-stub" />',
}
const feedStub = {
  props: ['alerts'],
  template: '<div data-test="top-alert">{{ alerts[0]?.title }}</div>',
}

function apiState(activeAlerts: number, urgent: number, severe: number): void {
  vi.mocked(overviewApi.getSummary).mockResolvedValue({
    onDuty: 128, deviceOnline: 36, deviceTotal: 38, activeAlerts, processingAlerts: 3,
    urgentAlerts: urgent, severeAlerts: severe, pendingAi: 5, riskyDevices: 2,
    onDutyDemo: true, deviceDemo: true, riskyDevicesDemo: true,
  })
  vi.mocked(overviewApi.getMap).mockResolvedValue({ baseDemo: true, liveOverlay: true, people: [], equipment: [], fences: [] })
  vi.mocked(overviewApi.getFeed).mockResolvedValue([
    { id: 'ALM-1', title: '人员进入龙门吊作业区域', level: '紧急', summary: 's', time: '22:14', area: '装卸区 A', objectName: '赵磊', status: '处理中', timeline: [] },
  ])
  vi.mocked(overviewApi.getTrend).mockResolvedValue({ demo: true, points: [] })
  vi.mocked(overviewApi.getDistribution).mockResolvedValue({ items: [] })
}

function mountOverview() {
  return mount(SafetyOverview, {
    global: {
      stubs: {
        SafetyStatCard: statStub,
        SafetyMap: mapStub,
        RealtimeAlertFeed: feedStub,
        RiskTrendChart: true,
        RiskDistributionChart: true,
        DeviceHealth: true,
        LoadingAreaPanel: true,
        AlertDrawer: true,
      },
    },
  })
}

describe('safety overview backed by overview api', () => {
  beforeEach(() => apiState(9, 1, 1))
  afterEach(() => vi.clearAllMocks())

  it('renders KPI from backend summary and live alert feed', async () => {
    const wrapper = mountOverview()
    await flushPromises()
    expect(wrapper.get('[data-label="活动告警"]').text()).toBe('9')
    // 高风险事件 = 紧急 1 + 严重 1
    expect(wrapper.get('[data-label="高风险事件"]').text()).toBe('2')
    expect(wrapper.get('[data-test="top-alert"]').text()).toBe('人员进入龙门吊作业区域')
  })

  it('keeps the map free of demo risk controls', async () => {
    const wrapper = mountOverview()
    await flushPromises()
    expect(wrapper.find('[data-test="toggle-risk"]').exists()).toBe(false)
  })
})

describe('DeviceHealth & SafetyStatCard visual states', () => {
  it('renders friendly pending badge instead of 0 / 0 when device total is zero', () => {
    const wrapper = mount(DeviceHealth, {
      props: {
        demo: false,
        items: [
          { label: '摄像头', online: 0, total: 0 },
          { label: '防碰撞设备', online: 4, total: 4 },
        ],
      },
      global: {
        stubs: {
          RouterLink: { template: '<a><slot /></a>' },
          ElIcon: { template: '<i><slot /></i>' },
        },
      },
    })
    const rows = wrapper.findAll('.device-health-row')
    expect(rows[0]!.text()).toContain('待接入')
    expect(rows[0]!.text()).toContain('暂未接入设备')
    expect(rows[0]!.text()).not.toContain('0 / 0')
    expect(rows[1]!.text()).toContain('4')
    expect(rows[1]!.text()).toContain('/ 4')
  })

  it('renders uniform bottom bar footer across default and risk stat cards', () => {
    const wrapper = mount(SafetyStatCard, {
      props: { label: '处置中', value: 4, suffix: '条', note: '其中 1 条紧急', icon: Clock, tone: 'amber', variant: 'default', progress: 44 },
      global: { stubs: { ElIcon: { template: '<i><slot /></i>' } } },
    })
    expect(wrapper.find('.safety-stat-card__foot .stat-progress').exists()).toBe(true)
  })

  it('SafetyMap gates manual status simulation behind simulatorEnabled and provides auto-restore option with compliant demo wording (P1-01)', async () => {
    const { default: SafetyMapSource } = await import('./SafetyMap.vue?raw')
    expect(SafetyMapSource).toContain('v-if="simulatorEnabled"')
    expect(SafetyMapSource).toContain('模拟状态标记：作业中（仅演示）')
    expect(SafetyMapSource).toContain('模拟状态标记：待机（仅演示）')
    expect(SafetyMapSource).toContain('恢复自动采信')
    expect(SafetyMapSource).not.toContain('启动作业（激活禁区）')
    expect(SafetyMapSource).not.toContain('切换待机（解除禁区）')
  })
})
