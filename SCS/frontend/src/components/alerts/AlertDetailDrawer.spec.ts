import { RouterLinkStub, flushPromises, shallowMount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import AlertDetailDrawer from './AlertDetailDrawer.vue'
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

function mountDrawer(alert = aiAlert) {
  return shallowMount(AlertDetailDrawer, {
    props: { modelValue: true, alert },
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
