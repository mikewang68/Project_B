import { mount, flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import SafetyOverview from './SafetyOverview.vue'
import DeviceHealth from './DeviceHealth.vue'
import SafetyStatCard from './SafetyStatCard.vue'
import SafetyMap from './SafetyMap.vue'
import { overviewApi } from '@/api/overview'
import { Clock } from '@element-plus/icons-vue'

const authMock = vi.hoisted(() => ({
  allowedPaths: new Set<string>(),
}))
const routerPush = vi.hoisted(() => vi.fn())

vi.mock('vue-router', () => ({
  useRoute: () => ({ query: {} }),
  useRouter: () => ({ push: routerPush }),
}))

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

vi.mock('@/stores/auth', () => ({
  useAuthStore: () => ({
    canPage: (path: string) => authMock.allowedPaths.has(path),
  }),
}))
vi.mock('@/api/screen', () => ({ screenApi: { getOverview: async () => ({}) } }))
vi.mock('@/stores/live', () => ({
  useLiveStore: () => ({ onAlertEvent: () => () => undefined, onReconnected: () => () => undefined }),
}))

const statStub = {
  props: ['label', 'value', 'note', 'clickable'],
  emits: ['select'],
  template: '<button type="button" class="stat-stub" :data-label="label" :data-clickable="String(Boolean(clickable))" :data-note="note" @click="$emit(\'select\')">{{ value }}</button>',
}
const mapStub = {
  template: '<div data-test="map-stub" />',
}
const feedStub = {
  props: ['alerts'],
  template: '<div data-test="top-alert">{{ alerts[0]?.title }}</div>',
}

function apiState(activeAlerts: number, urgent: number, severe: number, pendingAi = 5): void {
  vi.mocked(overviewApi.getSummary).mockResolvedValue({
    onDuty: 128, deviceOnline: 36, deviceTotal: 38, activeAlerts, processingAlerts: 3,
    urgentAlerts: urgent, severeAlerts: severe, pendingAi, riskyDevices: 2,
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
      config: { globalProperties: { $router: { push: routerPush } } as never },
      stubs: {
        SafetyStatCard: statStub,
        SafetyMap: mapStub,
        RealtimeAlertFeed: feedStub,
        RiskTrendChart: true,
        RiskDistributionChart: true,
        DeviceHealth: true,
        LoadingAreaPanel: true,
        AlertDrawer: true,
        ElIcon: { template: '<i><slot /></i>' },
      },
    },
  })
}

describe('safety overview backed by overview api', () => {
  beforeEach(() => {
    authMock.allowedPaths = new Set()
    routerPush.mockReset()
    apiState(9, 1, 1)
  })
  afterEach(() => vi.clearAllMocks())

  it('renders KPI from backend summary, uses friendly baseline wording, and hides click targets when unauthorized', async () => {
    const wrapper = mountOverview()
    await flushPromises()
    expect(wrapper.get('[data-label="活动告警"]').text()).toBe('9')
    // 高风险事件 = 紧急 1 + 严重 1
    expect(wrapper.get('[data-label="高风险事件"]').text()).toBe('2')
    expect(wrapper.get('[data-label="在岗人员"]').attributes('data-note')).toBe('演示基线数据')
    expect(wrapper.get('[data-test="top-alert"]').text()).toBe('人员进入龙门吊作业区域')

    // 无权限时 5 张 KPI 卡退化为不可点击，值班待办条不露出无权跳转按钮
    for (const card of wrapper.findAll('.stat-stub')) {
      expect(card.attributes('data-clickable')).toBe('false')
    }
    expect(wrapper.find('[data-testid="duty-go-alarms"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="duty-go-ai"]').exists()).toBe(false)
  })

  it('routes clickable KPI cards and duty todo bar strictly within authorized pages', async () => {
    authMock.allowedPaths = new Set(['/people', '/devices', '/alarms', '/ai'])
    const wrapper = mountOverview()
    await flushPromises()

    await wrapper.get('[data-label="在岗人员"]').trigger('click')
    expect(routerPush).toHaveBeenLastCalledWith({ path: '/people' })

    await wrapper.get('[data-label="在线设备"]').trigger('click')
    expect(routerPush).toHaveBeenLastCalledWith({ path: '/devices' })

    await wrapper.get('[data-label="活动告警"]').trigger('click')
    expect(routerPush).toHaveBeenLastCalledWith({ path: '/alarms', query: { status: '未关闭' } })

    await wrapper.get('[data-label="处置中"]').trigger('click')
    expect(routerPush).toHaveBeenLastCalledWith({ path: '/alarms', query: { status: '已确认未关闭' } })

    await wrapper.get('[data-label="高风险事件"]').trigger('click')
    expect(routerPush).toHaveBeenLastCalledWith({ path: '/alarms', query: { preset: 'high-risk', status: '未关闭' } })

    await wrapper.get('[data-testid="duty-go-alarms"]').trigger('click')
    expect(routerPush).toHaveBeenLastCalledWith({ path: '/alarms', query: { status: '未关闭' } })

    await wrapper.get('[data-testid="duty-go-ai"]').trigger('click')
    expect(routerPush).toHaveBeenLastCalledWith({ path: '/ai' })

    // 一键收起与重新展开值班待办引导条
    await wrapper.get('[data-testid="duty-guide-collapse"]').trigger('click')
    expect(wrapper.find('[data-testid="duty-guide-bar"]').exists()).toBe(false)
    await wrapper.get('[data-testid="duty-guide-expand"]').trigger('click')
    expect(wrapper.find('[data-testid="duty-guide-bar"]').exists()).toBe(true)
  })

  it('falls back device KPI card to /operations when /devices is unauthorized and renders calm state when no todos exist', async () => {
    authMock.allowedPaths = new Set(['/operations'])
    apiState(0, 0, 0, 0)
    const wrapper = mountOverview()
    await flushPromises()

    await wrapper.get('[data-label="在线设备"]').trigger('click')
    expect(routerPush).toHaveBeenLastCalledWith({ path: '/operations' })

    const bar = wrapper.get('[data-testid="duty-guide-bar"]')
    expect(bar.attributes('data-tone')).toBe('calm')
    expect(bar.text()).toContain('当前现场运行平稳')
  })

  it('keeps the map free of demo risk controls', async () => {
    const wrapper = mountOverview()
    await flushPromises()
    expect(wrapper.find('[data-test="toggle-risk"]').exists()).toBe(false)
  })
})

describe('DeviceHealth, SafetyStatCard & SafetyMap newcomer UX states', () => {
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

  it('supports keyboard Enter/Space and action hint only when clickable', async () => {
    const staticCard = mount(SafetyStatCard, {
      props: { label: '处置中', value: 4, suffix: '条', note: '其中 1 条紧急', icon: Clock, tone: 'amber', variant: 'default', progress: 44, clickable: false },
      global: { stubs: { ElIcon: { template: '<i><slot /></i>' } } },
    })
    expect(staticCard.find('.safety-stat-card__foot .stat-progress').exists()).toBe(true)
    expect(staticCard.find('.safety-stat-card__action').exists()).toBe(false)
    expect(staticCard.attributes('role')).toBeUndefined()
    await staticCard.trigger('click')
    expect(staticCard.emitted('select')).toBeUndefined()

    const clickableCard = mount(SafetyStatCard, {
      props: { label: '活动告警', value: 9, suffix: '条', note: 'AI 待复核 3 条', icon: Clock, tone: 'blue', variant: 'signal', clickable: true },
      global: { stubs: { ElIcon: { template: '<i><slot /></i>' } } },
    })
    expect(clickableCard.find('.safety-stat-card__action').text()).toContain('查看 ↗')
    expect(clickableCard.attributes('role')).toBe('button')
    expect(clickableCard.attributes('tabindex')).toBe('0')
    await clickableCard.trigger('keydown.enter')
    await clickableCard.trigger('keydown.space')
    expect(clickableCard.emitted('select')).toHaveLength(2)
  })

  it('formats collision TTC in newcomer-friendly wording with explanatory tooltip on SafetyMap', async () => {
    const wrapper = mount(SafetyMap, {
      props: {
        people: [],
        fences: [],
        focusEquipmentId: 'CRANE-01',
        equipment: [
          { id: 'CRANE-01', name: '1#龙门吊', type: 'crane', state: 'danger', x: 35, y: 35, status: '作业中', liveOverlay: true },
          { id: 'VEH-07', name: '7#转运车', type: 'vehicle', state: 'warning', x: 45, y: 39, status: '行驶中', liveOverlay: true },
        ],
        collisionPairs: [
          { id: 'CRANE-01:VEH-07', fromId: 'CRANE-01', toId: 'VEH-07', distance: 4.8, relSpeed: 1.5, direction: '接近', risk: '严重', state: 'danger', radarDown: false, ttcSeconds: 3.2, live: true },
        ],
      },
      global: {
        stubs: {
          SafetyMapCanvas: { template: '<div><slot name="overlay" :popup-style="{}" /></div>' },
          MapAreaQuickBar: true,
          RouterLink: { template: '<a><slot /></a>' },
          ElIcon: { template: '<i><slot /></i>' },
        },
      },
    })
    await flushPromises()
    expect(wrapper.text()).toContain('预计碰撞 3.2s (TTC)')
    const ttcNode = wrapper.findAll('dd').find((el) => el.text().includes('预计碰撞 3.2s (TTC)'))
    expect(ttcNode?.attributes('title')).toContain('预计碰撞时间')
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

  it('InterlockWorkbenchView hides developer psms-simulation parameter in 404 wording', async () => {
    const { default: InterlockSource } = await import('@/views/InterlockWorkbenchView.vue?raw')
    expect(InterlockSource).toContain('当前环境未开启工单联锁仿真工作台（正常生产态默认关闭，不影响其余安全监控功能）。')
    expect(InterlockSource).not.toContain('psms-simulation')
  })
})
