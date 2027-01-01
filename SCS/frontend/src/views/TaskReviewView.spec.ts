import { mount, flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import TaskReviewView from './TaskReviewView.vue'
import { taskReviewApi } from '@/api/taskReview'
import { useAuthStore } from '@/stores/auth'
import { closeBpocModal, openTaskReplay, openVideoClipByTime } from '@/utils/bpocReplayVideoSdk'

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
    vi.useFakeTimers()
    mocked.timeline.mockResolvedValue(timelineFixture() as never)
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
})
