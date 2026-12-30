import { RouterLinkStub, flushPromises, shallowMount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import AlertDetailDrawer from './AlertDetailDrawer.vue'
import AlertLinkageStatus from './AlertLinkageStatus.vue'
import { aiEventApi } from '@/api/aiEvents'
import type { AlertEvent } from '@/types/alert'
import type { AiEvent } from '@/types/ai'

const canPage = vi.hoisted(() => vi.fn<(path: string) => boolean>())
vi.mock('@/stores/auth', () => ({ useAuthStore: () => ({ canPage }) }))

vi.mock('@/api/aiEvents', () => ({
  aiEventApi: { getAiEventByAlert: vi.fn() },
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
