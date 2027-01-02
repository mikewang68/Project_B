import { mount, flushPromises } from '@vue/test-utils'
import { reactive } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import TaskReviewView from './TaskReviewView.vue'
import { alertApi } from '@/api/alerts'
import { taskReviewApi } from '@/api/taskReview'
import { useAuthStore } from '@/stores/auth'
import { closeBpocModal, openTaskReplay, openVideoClipByTime } from '@/utils/bpocReplayVideoSdk'

const routeState = vi.hoisted(() => ({ current: null as null | { query: Record<string, string> } }))

vi.mock('vue-router', () => ({
  useRoute: () => routeState.current!,
}))

vi.mock('@/api/alerts', () => ({
  alertApi: { getAlerts: vi.fn() },
}))

vi.mock('@/api/taskReview', () => ({
  taskReviewApi: { timeline: vi.fn(), reviewPack: vi.fn() },
}))

vi.mock('@/utils/bpocReplayVideoSdk', () => ({
  openTaskReplay: vi.fn(() => 'https://dts.bproject.de5.net/sso/start?page=DTS%3Ahome'),
  openVideoClipByTime: vi.fn(async () => 'https://dts.bproject.de5.net/sso/start?page=DTS%3Ahome'),
  closeBpocModal: vi.fn(),
}))

vi.mock('element-plus/es', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
}))

const mocked = vi.mocked(taskReviewApi)

function timelineFixture() {
  return {
    taskId: 'TL-GY000101',
    generatedAt: '2026-12-25T03:00:00+08:00',
    readonly: true,
    summary: { eventCount: 3, alertCount: 1, operationCount: 1, startAt: '2026-12-22T08:35:00+08:00', endAt: '2026-12-22T08:40:00+08:00' },
    alerts: [{
      alertId: 'ALM-T1', title: '联锁中断', risk: '严重', status: '待确认',
      occurredAt: '2026-12-22T08:36:00+08:00', deviceCode: 'CRANE-01', area: '龙门吊作业区',
      eventType: '联锁中断', source: '安全联锁',
    }],
    operations: [],
    timeline: [
      { at: '2026-12-22T08:35:00+08:00', seq: 1, category: 'EXTERNAL', type: 'PROCESS_STEP', title: '工序：工序组织 / 卸车', detail: '节点 区域清场', refId: 'CMD-101', source: 'PSMS_TIMELINE' },
      { at: '2026-12-22T08:36:00+08:00', seq: 2, category: 'ALERT', type: 'ALERT_CREATED', title: '告警产生：联锁中断', detail: '设备 CRANE-01', refId: 'ALM-T1', source: 'SCS_ALERT' },
      { at: '2026-12-22T08:40:00+08:00', seq: 3, category: 'AUDIT', type: 'CONFIRM', title: '操作留痕：CONFIRM', detail: '确认告警', refId: 'AUD-1', source: 'SCS_AUDIT_BUSINESS' },
    ],
    warnings: [],
  }
}

describe('TaskReviewView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    routeState.current = reactive({ query: {} as Record<string, string> })
    vi.useFakeTimers()
    mocked.timeline.mockResolvedValue(timelineFixture() as never)
    vi.mocked(alertApi.getAlerts).mockResolvedValue({ list: [], total: 0, page: 1, pageSize: 20 } as never)
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  function mountView() {
    return mount(TaskReviewView, {
      global: { stubs: { RouterLink: { template: '<a><slot /></a>' } } },
    })
  }

  async function searchTask(wrapper: ReturnType<typeof mountView>) {
    await wrapper.find('input[placeholder="如 TL-GY000101"]').setValue('TL-GY000101')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
  }

  it('空态提示与查询后渲染汇总、告警和事件明细', async () => {
    const wrapper = mountView()
    expect(wrapper.text()).toContain('请输入工单号（TaskID）后点击「查询复盘」')

    await searchTask(wrapper)
    expect(mocked.timeline).toHaveBeenCalledTimes(1)
    expect(mocked.timeline).toHaveBeenCalledWith('TL-GY000101')
    expect(wrapper.text()).toContain('只读回放')
    expect(wrapper.text()).toContain('ALM-T1')
    expect(wrapper.text()).toContain('外部工序')
    expect(wrapper.text()).toContain('事件明细（游标之前 3 / 3）')
  })

  it('拖动只读滑块只改变游标展示，不发送任何控制写请求', async () => {
    const wrapper = mountView()
    await searchTask(wrapper)

    const slider = wrapper.find('input.tr-slider')
    await slider.setValue('1')
    await flushPromises()

    expect(wrapper.text()).toContain('事件明细（游标之前 1 / 3）')
    expect(wrapper.text()).not.toContain('操作留痕：CONFIRM')
    // 只调用过只读 timeline 接口，且仅一次
    expect(mocked.timeline).toHaveBeenCalledTimes(1)
    expect(mocked.reviewPack).not.toHaveBeenCalled()
  })

  it('播放时游标随 fake timers 推进，播完自动停止', async () => {
    const wrapper = mountView()
    await searchTask(wrapper)

    // 游标先归零再播放（cursor=0 时不展示 cursorEvent，修复 P2）
    await wrapper.findAll('button').find(b => b.text() === '重置')!.trigger('click')
    expect(wrapper.text()).toContain('事件明细（游标之前 0 / 3）')
    expect(wrapper.find('.tr-cursor-event').exists()).toBe(false)

    await wrapper.findAll('button').find(b => b.text() === '播放')!.trigger('click')
    expect(wrapper.text()).toContain('暂停')

    await vi.advanceTimersByTimeAsync(1000)
    expect(wrapper.text()).toContain('事件明细（游标之前 1 / 3）')

    await vi.advanceTimersByTimeAsync(3000)
    expect(wrapper.text()).toContain('事件明细（游标之前 3 / 3）')
    expect(wrapper.text()).toContain('播放')
  })

  it('倍速切换后播放间隔随之缩短', async () => {
    const wrapper = mountView()
    await searchTask(wrapper)
    await wrapper.findAll('button').find(b => b.text() === '重置')!.trigger('click')
    await wrapper.findAll('button').find(b => b.text() === '4x')!.trigger('click')
    await wrapper.findAll('button').find(b => b.text() === '播放')!.trigger('click')
    await vi.advanceTimersByTimeAsync(250)
    expect(wrapper.text()).toContain('事件明细（游标之前 1 / 3）')
  })

  it('未输入工单号时提示中文错误且不发请求', async () => {
    const wrapper = mountView()
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(wrapper.text()).toContain('请输入工单号（TaskID）')
    expect(mocked.timeline).not.toHaveBeenCalled()
  })

  it('仅具备告警中心权限的用户显示返回告警中心而非运维监控（P1-15）', () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const auth = useAuthStore()
    auth.setCurrentUser({
      id: 'u-alarm', name: '告警值班员', role: '安全员', team: '', shift: '', online: true,
      permissions: ['safety:module:alert:view'], readOnly: false, csrfToken: '', authorizationVersion: '',
      menuOperations: { 'SCS:alarms': ['VIEW'] }, centralAdminLevel: null, scopedRealtime: false,
    })
    const wrapper = mount(TaskReviewView, {
      global: { plugins: [pinia], stubs: { RouterLink: { template: '<a><slot /></a>' } } },
    })
    expect(wrapper.text()).toContain('返回告警中心 ↗')
    expect(wrapper.text()).not.toContain('返回运维监控 ↗')
  })

  it('查询出任务后渲染三维纯动画复现与提取视频按钮，只读角色可点击、入参准确且零 _blank', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const auth = useAuthStore()
    auth.setCurrentUser({
      id: 'u-ro', name: '只读审计员', role: '审计员', team: '', shift: '', online: true,
      permissions: ['safety:module:alert:view'], readOnly: true, csrfToken: '', authorizationVersion: '',
      menuOperations: { 'SCS:alarms': ['VIEW'] }, centralAdminLevel: null, scopedRealtime: false,
      activeProjectId: 'PROJECT_B', activeRegionId: 'SHEN_TIE',
    })
    const openSpy = vi.spyOn(window, 'open').mockImplementation(() => null)
    const wrapper = mount(TaskReviewView, {
      global: { plugins: [pinia], stubs: { RouterLink: { template: '<a><slot /></a>' } } },
    })
    await searchTask(wrapper)

    // 拖动游标至第 2 条告警事件，验证携带当前游标时刻与设备
    await wrapper.find('input.tr-slider').setValue('2')
    await flushPromises()

    const replayBtn = wrapper.findAll('button').find((b) => b.text() === '三维纯动画复现（DTS）')
    const videoBtn = wrapper.findAll('button').find((b) => b.text() === '提取视频')
    expect(replayBtn).toBeDefined()
    expect(videoBtn).toBeDefined()
    expect(wrapper.findAll('a[target="_blank"]')).toHaveLength(0)

    await replayBtn!.trigger('click')
    expect(vi.mocked(openTaskReplay)).toHaveBeenCalledWith(expect.objectContaining({
      taskId: 'TL-GY000101',
      systemCode: 'SCS',
      projectId: 'PROJECT_B',
      regionId: 'SHEN_TIE',
      focusTime: '2026-12-22T08:36:00+08:00',
      mode: 'same-tab',
    }))

    await videoBtn!.trigger('click')
    await flushPromises()
    expect(vi.mocked(openVideoClipByTime)).toHaveBeenCalledWith(expect.objectContaining({
      systemCode: 'SCS',
      taskId: 'TL-GY000101',
      targetTime: '2026-12-22T08:36:00+08:00',
      deviceCode: 'CRANE-01',
      areaCode: '龙门吊作业区',
      projectId: 'PROJECT_B',
      regionId: 'SHEN_TIE',
      mode: 'modal-iframe',
    }))
    expect(openSpy).not.toHaveBeenCalled()
    openSpy.mockRestore()

    // 卸载视图时主动清理页内模态框（防止路由切换残留 iframe）
    wrapper.unmount()
    expect(vi.mocked(closeBpocModal)).toHaveBeenCalled()
  })

  it('有 /alarms 查看权限时提取去重后的最近真实工单胶囊，点击立即查询复盘', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const auth = useAuthStore()
    auth.setCurrentUser({
      id: 'u-alarm', name: '告警值班员', role: '安全员', team: '', shift: '', online: true,
      permissions: ['safety:module:alert:view'], readOnly: false, csrfToken: '', authorizationVersion: '',
      menuOperations: { 'SCS:alarms': ['VIEW'] }, centralAdminLevel: null, scopedRealtime: false,
    })
    vi.mocked(alertApi.getAlerts).mockResolvedValue({
      page: 1,
      pageSize: 20,
      total: 4,
      list: [
        { id: 'ALM-1', taskId: 'TASK-SCS-JOINT-20261229A', title: '设备防碰撞', area: '钢材装卸区 A', risk: '紧急' },
        { id: 'ALM-2', taskId: 'TASK-SCS-JOINT-20261229A', title: '重复工单应去重', area: '钢材装卸区 A', risk: '一般' },
        { id: 'ALM-3', taskId: 'TASK-SCS-JOINT-20261229B', title: '人员越界', area: '铁路装卸线', risk: '严重' },
        { id: 'ALM-4', taskId: '', title: '无工单号忽略', area: '翻箱区', risk: '一般' },
      ],
    } as never)

    const wrapper = mount(TaskReviewView, {
      global: { plugins: [pinia], stubs: { RouterLink: { template: '<a><slot /></a>' } } },
    })
    await flushPromises()

    expect(alertApi.getAlerts).toHaveBeenCalledWith({ page: 1, pageSize: 20 })
    const chips = wrapper.findAll('[data-testid="recent-task-chip"]')
    expect(chips).toHaveLength(2)
    expect(chips[0]!.text()).toContain('TASK-SCS-JOINT-20261229A')
    expect(chips[1]!.text()).toContain('TASK-SCS-JOINT-20261229B')

    await chips[1]!.trigger('click')
    await flushPromises()
    expect(mocked.timeline).toHaveBeenCalledWith('TASK-SCS-JOINT-20261229B')
  })

  it('无 /alarms 权限或拉取失败时静默降级，不弹错且不伪造假工单', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const auth = useAuthStore()
    auth.setCurrentUser({
      id: 'u-no-alarm', name: '运维只读员', role: '运维', team: '', shift: '', online: true,
      permissions: ['safety:module:ops:view'], readOnly: true, csrfToken: '', authorizationVersion: '',
      menuOperations: { 'SCS:operations': ['VIEW'] }, centralAdminLevel: 'L4_OPERATOR', scopedRealtime: false,
    })

    const wrapper = mount(TaskReviewView, {
      global: { plugins: [pinia], stubs: { RouterLink: { template: '<a><slot /></a>' } } },
    })
    await flushPromises()
    expect(alertApi.getAlerts).not.toHaveBeenCalled()
    expect(wrapper.findAll('[data-testid="recent-task-chip"]')).toHaveLength(0)
    expect(wrapper.get('[data-testid="recent-tasks-hint"]').text()).toContain('暂无可自动提取的近期关联工单')
  })

  it('支持 URL Query ?taskId=... 挂载后自动填入并触发查询', async () => {
    routeState.current!.query = { taskId: 'TASK-SCS-JOINT-20261229A' }
    const wrapper = mount(TaskReviewView, {
      global: {
        config: { globalProperties: { $router: {} } as never },
        stubs: { RouterLink: { template: '<a><slot /></a>' } },
      },
    })
    await flushPromises()
    expect(mocked.timeline).toHaveBeenCalledWith('TASK-SCS-JOINT-20261229A')
    expect((wrapper.find('input[placeholder="如 TL-GY000101"]').element as HTMLInputElement).value).toBe('TASK-SCS-JOINT-20261229A')
  })

  it('防止乱序异步响应覆盖新工单，并在卸载时作废在途请求回调（P2-02）', async () => {
    let resolveSlow!: (v: ReturnType<typeof timelineFixture>) => void
    let resolveFast!: (v: ReturnType<typeof timelineFixture>) => void
    const slowPromise = new Promise<ReturnType<typeof timelineFixture>>((r) => { resolveSlow = r })
    const fastPromise = new Promise<ReturnType<typeof timelineFixture>>((r) => { resolveFast = r })

    mocked.timeline.mockImplementation((id: string) => {
      if (id === 'TL-OLD') return slowPromise as never
      if (id === 'TL-NEW') return fastPromise as never
      return Promise.resolve({ ...timelineFixture(), taskId: id }) as never
    })

    routeState.current!.query = { taskId: 'TL-OLD' }
    const wrapper = mount(TaskReviewView, {
      global: {
        config: { globalProperties: { $router: {} } as never },
        stubs: { RouterLink: { template: '<a><slot /></a>' } },
      },
    })
    await flushPromises()
    expect(mocked.timeline).toHaveBeenCalledWith('TL-OLD')

    // 新工单在旧工单尚未返回时发起并先返回
    routeState.current!.query = { taskId: 'TL-NEW' }
    await flushPromises()
    expect(mocked.timeline).toHaveBeenCalledWith('TL-NEW')

    resolveFast({
      ...timelineFixture(),
      taskId: 'TL-NEW',
      alerts: [{ ...timelineFixture().alerts[0]!, alertId: 'ALM-NEW' }],
    })
    await flushPromises()
    expect(wrapper.text()).toContain('ALM-NEW')

    // 旧工单延迟返回，不得覆盖当前 TL-NEW 结果
    resolveSlow({
      ...timelineFixture(),
      taskId: 'TL-OLD',
      alerts: [{ ...timelineFixture().alerts[0]!, alertId: 'ALM-OLD-STALE' }],
    })
    await flushPromises()
    expect(wrapper.text()).toContain('ALM-NEW')
    expect(wrapper.text()).not.toContain('ALM-OLD-STALE')

    // 卸载时作废仍在途的 timeline 与 recentTasks 回调
    let resolveAfterUnmount!: (v: unknown) => void
    let resolveRecentAfterUnmount!: (v: unknown) => void
    mocked.timeline.mockReturnValueOnce(new Promise((r) => { resolveAfterUnmount = r }) as never)
    vi.mocked(alertApi.getAlerts).mockReturnValueOnce(new Promise((r) => { resolveRecentAfterUnmount = r }) as never)

    const pinia = createPinia()
    setActivePinia(pinia)
    const auth = useAuthStore()
    auth.setCurrentUser({
      id: 'u-alarm', name: '告警值班员', role: '安全员', team: '', shift: '', online: true,
      permissions: ['safety:module:alert:view'], readOnly: false, csrfToken: '', authorizationVersion: '',
      menuOperations: { 'SCS:alarms': ['VIEW'] }, centralAdminLevel: null, scopedRealtime: false,
    })
    routeState.current!.query = { taskId: 'TL-PENDING' }
    const wrapper2 = mount(TaskReviewView, {
      global: {
        plugins: [pinia],
        config: { globalProperties: { $router: {} } as never },
        stubs: { RouterLink: { template: '<a><slot /></a>' } },
      },
    })
    await flushPromises()
    wrapper2.unmount()
    resolveAfterUnmount(timelineFixture())
    resolveRecentAfterUnmount({ list: [{ id: 'ALM-1', taskId: 'TL-LATE' }], total: 1, page: 1, pageSize: 20 })
    await flushPromises()
  })

  it('校验工单号 maxlength=128 及格式正则，非法或超长输入与 URL Query 均给出友好提示且不请求后端（P2-02）', async () => {
    const wrapper = mountView()
    const input = wrapper.find('input[placeholder="如 TL-GY000101"]')
    expect(input.attributes('maxlength')).toBe('128')

    // 非法字符 / 非字母数字开头
    await input.setValue('-INVALID/TASK!')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(wrapper.text()).toContain('工单号格式不正确')
    expect(mocked.timeline).not.toHaveBeenCalled()

    // 超出 128 字符
    await input.setValue('A'.repeat(129))
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(wrapper.text()).toContain('128')
    expect(mocked.timeline).not.toHaveBeenCalled()

    // 边界 128 字符合法工单号应放行
    const valid128 = `T${'a_.:-0'.repeat(21)}1`
    expect(valid128.length).toBe(128)
    await input.setValue(valid128)
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(mocked.timeline).toHaveBeenCalledWith(valid128)
    wrapper.unmount()

    // URL Query 非法工单号亦拦截且不发起后端请求
    mocked.timeline.mockClear()
    routeState.current!.query = { taskId: '非法工单!@#' }
    const wrapper2 = mount(TaskReviewView, {
      global: {
        config: { globalProperties: { $router: {} } as never },
        stubs: { RouterLink: { template: '<a><slot /></a>' } },
      },
    })
    await flushPromises()
    expect(wrapper2.text()).toContain('工单号格式不正确')
    expect(mocked.timeline).not.toHaveBeenCalled()
    wrapper2.unmount()
  })
})
