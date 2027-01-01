import { RouterLinkStub, flushPromises, shallowMount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import AlertDetailDrawer from './AlertDetailDrawer.vue'
import AlertLinkageStatus from './AlertLinkageStatus.vue'
import { aiEventApi } from '@/api/aiEvents'
import type { AlertEvent } from '@/types/alert'
import type { AiEvent } from '@/types/ai'
import { closeBpocModal, openTaskReplay, openVideoClipByTime } from '@/utils/bpocReplayVideoSdk'

const canPage = vi.hoisted(() => vi.fn<(path: string) => boolean>())
vi.mock('@/stores/auth', () => ({
  useAuthStore: () => ({ canPage, activeProjectId: 'PROJECT_B', activeRegionId: 'SHEN_TIE' }),
}))

vi.mock('@/api/aiEvents', () => ({
  aiEventApi: { getAiEventByAlert: vi.fn() },
}))

vi.mock('@/utils/bpocReplayVideoSdk', () => ({
  openTaskReplay: vi.fn(() => 'https://dts.bproject.de5.net/sso/start?page=DTS%3Ahome'),
  openVideoClipByTime: vi.fn(async () => 'https://dts.bproject.de5.net/sso/start?page=DTS%3Ahome'),
  closeBpocModal: vi.fn(),
}))

const aiAlert = {
  id: 'ALM-AI-1',
  title: '作业人员未佩戴安全帽（AI 复核确认）',
  risk: '严重',
  eventType: '未佩戴安全帽',
  time: '12:00:00',
  area: '装卸区 A',
  target: '作业人员 P-1042',
  source: 'AI违规',
  status: '待处理',
  assignee: '待分配',
  ruleId: '',
  ruleVersion: '',
  durationSec: 3,
  evidence: {
    kind: 'ai', scene: 'helmet', boxes: [], confidence: 94.8,
    model: 'PPE-Detection-v2.4.1', camera: 'CAM-03', time: '12:00:00',
  },
  linkageAvailable: false,
  linkage: [],
  timeline: [],
} as unknown as AlertEvent

const aiEvent = {
  id: 'AI-E-1', camera: 'CAM-03', model: 'PPE-Detection-v2.4.1',
} as unknown as AiEvent

function mountDrawer(alert = aiAlert, simulatorEnabled?: boolean) {
  return shallowMount(AlertDetailDrawer, {
    props: { modelValue: true, alert, simulatorEnabled },
    global: {
      stubs: {
        ElDrawer: { props: ['modelValue'], template: '<aside v-if="modelValue"><slot /></aside>' },
        ElIcon: true,
        RouterLink: RouterLinkStub,
      },
      directives: { loading: {}, permission: {} },
    },
  })
}

describe('AlertDetailDrawer cross-module links', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    canPage.mockReturnValue(true)
  })

  it('skips AI lookup and hides inaccessible links for an alerts-only user', async () => {
    canPage.mockImplementation(path => path === '/alarms')
    const wrapper = mountDrawer()
    await flushPromises()
    expect(aiEventApi.getAiEventByAlert).not.toHaveBeenCalled()
    expect(wrapper.findAllComponents(RouterLinkStub)).toHaveLength(0)
    expect(wrapper.text()).toContain(aiAlert.title)
  })

  it('keeps the raw AI event when model and operations permissions are absent', async () => {
    canPage.mockImplementation(path => path === '/ai')
    vi.mocked(aiEventApi.getAiEventByAlert).mockResolvedValueOnce(aiEvent)
    const wrapper = mountDrawer()
    await flushPromises()
    expect(wrapper.findAllComponents(RouterLinkStub).map(link => link.props('to')))
      .toEqual([{ path: '/ai', query: { eventId: 'AI-E-1' } }])
  })

  it('links an AI alert to its raw event, model and camera diagnostics', async () => {
    vi.mocked(aiEventApi.getAiEventByAlert).mockResolvedValueOnce(aiEvent)
    const wrapper = mountDrawer()
    await flushPromises()

    const targets = wrapper.findAllComponents(RouterLinkStub).map((link) => link.props('to'))
    expect(targets).toContainEqual({ path: '/ai', query: { eventId: 'AI-E-1' } })
    expect(targets).toContainEqual({ path: '/ai/models', query: { model: 'MODEL-YOLO-PPE-01' } })
    expect(targets).toContainEqual({ path: '/operations', query: { device: 'CAM-03' } })
    expect(wrapper.text()).toContain('未关联规则')
  })

  it('keeps AI and camera entry points when the raw event cannot be loaded', async () => {
    vi.mocked(aiEventApi.getAiEventByAlert).mockRejectedValueOnce(new Error('not found'))
    const wrapper = mountDrawer()
    await flushPromises()

    const targets = wrapper.findAllComponents(RouterLinkStub).map((link) => link.props('to'))
    expect(targets).toContainEqual({ path: '/ai', query: {} })
    expect(targets).toContainEqual({ path: '/operations', query: { device: 'CAM-03' } })
  })
})

describe('告警详情的联动状态', () => {
  const waiting = { ...aiAlert, linkageAvailable: true, linkage: [{ id: 'plc', label: 'PLC', state: 'wait', detail: '等待回执' }] } as AlertEvent
  const shown = (alert: AlertEvent, simulatorEnabled: boolean) =>
    mountDrawer(alert, simulatorEnabled).findComponent(AlertLinkageStatus).exists()

  beforeEach(() => {
    vi.clearAllMocks()
    canPage.mockReturnValue(false)
  })

  it('未接联动设备且没有记录时，模拟关闭不展示“等待执行”的步骤', () => {
    expect(shown(waiting, false)).toBe(false)
    expect(shown(waiting, true)).toBe(true)
  })

  it('声光告警、已有执行记录或已登记现场确认的告警照常展示', () => {
    expect(shown({ ...waiting, soundLightOnly: true }, false)).toBe(true)
    expect(shown({ ...waiting, linkageFailed: true }, false)).toBe(true)
    expect(shown({ ...waiting, takeover: true }, false)).toBe(true)
    expect(shown({ ...waiting, linkage: [{ ...waiting.linkage[0]!, state: 'success' }] }, false)).toBe(true)
  })
})

describe('AlertDetailDrawer 三维复现与视频提取只读入口', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    canPage.mockReturnValue(false)
  })

  it('无 taskId 时仅展示提取视频按钮，只读角色点击以 modal-iframe 带入告警时刻、摄像头与区域且零 _blank', async () => {
    const openSpy = vi.spyOn(window, 'open').mockImplementation(() => null)
    const alertWithIso = {
      ...aiAlert,
      occurredAt: '2026-12-25T09:05:30+08:00',
    } as AlertEvent
    const wrapper = mountDrawer(alertWithIso, false)
    await flushPromises()

    expect(wrapper.findAll('button').find((b) => b.text() === '三维复现')).toBeUndefined()
    const videoBtn = wrapper.findAll('button').find((b) => b.text() === '提取视频')
    expect(videoBtn).toBeDefined()

    await videoBtn!.trigger('click')
    await flushPromises()
    expect(vi.mocked(openVideoClipByTime)).toHaveBeenCalledWith(expect.objectContaining({
      systemCode: 'SCS',
      targetTime: '2026-12-25T09:05:30+08:00',
      cameraCode: 'CAM-03',
      areaCode: '装卸区 A',
      projectId: 'PROJECT_B',
      regionId: 'SHEN_TIE',
      mode: 'modal-iframe',
    }))
    expect(openSpy).not.toHaveBeenCalled()
    openSpy.mockRestore()
  })

  it('有 taskId 时同时展示三维复现与提取视频，传入 taskId/设备/区域/时刻，关闭抽屉清理模态框', async () => {
    const openSpy = vi.spyOn(window, 'open').mockImplementation(() => null)
    const taskAlert = {
      ...aiAlert,
      id: 'ALM-STEEL-1',
      taskId: 'SAMPLE-STEEL-TL-GY000001',
      target: '装车设备 BC-07',
      area: 'REBAR_HANDOVER',
      source: '设备防碰撞',
      occurredAt: '2026-12-25T09:05:30+08:00',
      evidence: { kind: 'collision', distance: 2.1, relSpeed: 1.2, trend: [4, 3, 2.1], radar: 'RADAR-01', brakeDistance: '1.5m' },
    } as unknown as AlertEvent
    const wrapper = mountDrawer(taskAlert, false)
    await flushPromises()

    const replayBtn = wrapper.findAll('button').find((b) => b.text() === '三维复现')
    const videoBtn = wrapper.findAll('button').find((b) => b.text() === '提取视频')
    expect(replayBtn).toBeDefined()
    expect(videoBtn).toBeDefined()

    await replayBtn!.trigger('click')
    expect(vi.mocked(openTaskReplay)).toHaveBeenCalledWith(expect.objectContaining({
      taskId: 'SAMPLE-STEEL-TL-GY000001',
      systemCode: 'SCS',
      projectId: 'PROJECT_B',
      regionId: 'SHEN_TIE',
      focusTime: '2026-12-25T09:05:30+08:00',
      mode: 'same-tab',
    }))

    await videoBtn!.trigger('click')
    await flushPromises()
    expect(vi.mocked(openVideoClipByTime)).toHaveBeenCalledWith(expect.objectContaining({
      systemCode: 'SCS',
      taskId: 'SAMPLE-STEEL-TL-GY000001',
      targetTime: '2026-12-25T09:05:30+08:00',
      deviceCode: 'BC-07',
      areaCode: 'REBAR_HANDOVER',
      mode: 'modal-iframe',
    }))

    await wrapper.setProps({ modelValue: false })
    expect(vi.mocked(closeBpocModal)).toHaveBeenCalled()
    expect(openSpy).not.toHaveBeenCalled()
    openSpy.mockRestore()
  })

  it('P2-3：放宽自定义机位编码（CAM-REBAR-04 / CAM-101）透传，同时排除含空白与中文占位符', async () => {
    canPage.mockReturnValue(true)
    vi.mocked(aiEventApi.getAiEventByAlert).mockResolvedValueOnce({
      id: 'AI-E-CUSTOM',
      camera: 'CAM-REBAR-04',
      model: 'PPE-Detection-v2.4.1',
    } as unknown as AiEvent)
    const customCamAlert = {
      ...aiAlert,
      id: 'ALM-CUSTOM-CAM',
      occurredAt: '2026-12-25T09:05:30+08:00',
      evidence: {
        kind: 'ai', scene: 'helmet', boxes: [], confidence: 93.1,
        model: 'PPE-Detection-v2.4.1', camera: 'CAM-REBAR-04', time: '09:05:30',
      },
    } as unknown as AlertEvent
    const wrapper = mountDrawer(customCamAlert, false)
    await flushPromises()

    const targets = wrapper.findAllComponents(RouterLinkStub).map((link) => link.props('to'))
    expect(targets).toContainEqual({ path: '/operations', query: { device: 'CAM-REBAR-04' } })

    const videoBtn = wrapper.findAll('button').find((b) => b.text() === '提取视频')
    await videoBtn!.trigger('click')
    await flushPromises()
    expect(vi.mocked(openVideoClipByTime)).toHaveBeenCalledWith(expect.objectContaining({
      cameraCode: 'CAM-REBAR-04',
      mode: 'modal-iframe',
    }))

    // 中文占位符与含空白机位号被安全过滤为 undefined
    vi.clearAllMocks()
    canPage.mockReturnValue(false)
    for (const invalidCam of ['未绑定机位', 'CAM 04', '—']) {
      const badCamAlert = {
        ...aiAlert,
        id: `ALM-BAD-${invalidCam}`,
        occurredAt: '2026-12-25T09:05:30+08:00',
        evidence: {
          kind: 'ai', scene: 'helmet', boxes: [], confidence: 90,
          model: 'PPE-Detection-v2.4.1', camera: invalidCam, time: '09:05:30',
        },
      } as unknown as AlertEvent
      const badWrapper = mountDrawer(badCamAlert, false)
      await flushPromises()
      await badWrapper.findAll('button').find((b) => b.text() === '提取视频')!.trigger('click')
      await flushPromises()
      expect(vi.mocked(openVideoClipByTime)).toHaveBeenLastCalledWith(expect.objectContaining({
        cameraCode: undefined,
      }))
      badWrapper.unmount()
    }
  })
})
