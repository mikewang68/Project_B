import { flushPromises, shallowMount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ElMessage } from 'element-plus/es'
import AiReviewView from './AiReviewView.vue'
import AIEventDrawer from '@/components/ai/AIEventDrawer.vue'
import AIEventGrid from '@/components/ai/AIEventGrid.vue'
import { ApiError } from '@/api/http'

const api = vi.hoisted(() => ({
  getAiEvents: vi.fn(async () => ({ list: [], total: 0, metrics: {}, facets: { areas: [], cameras: [] } })),
  getAiEventDetail: vi.fn(),
  markUncertain: vi.fn(),
  getEdgeStatus: vi.fn(async () => ({ online: false, streamRunning: false })),
}))
vi.mock('@/api/aiEvents', () => ({ aiEventApi: api, confidenceParam: () => undefined, timeBucketParam: () => undefined }))
vi.mock('@/stores/live', () => ({ useLiveStore: () => ({ onAlertEvent: () => () => {}, onReconnected: () => () => {} }) }))
vi.mock('vue-router', () => ({ useRoute: () => ({ query: {}, path: '/ai' }), useRouter: () => ({ replace: vi.fn() }) }))

async function openPendingEvent() {
  api.getAiEventDetail.mockResolvedValueOnce({ id: 'AI-E-1', status: '待复核' })
  const wrapper = shallowMount(AiReviewView, { global: { stubs: { RouterLink: true } } })
  await flushPromises()
  wrapper.getComponent(AIEventGrid).vm.$emit('open', { id: 'AI-E-1' })
  await flushPromises()
  return { wrapper, drawer: wrapper.getComponent(AIEventDrawer) }
}

describe('AI 复核被拒绝时', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.spyOn(console, 'warn').mockImplementation(() => {})
  })

  it('别人已先处理（409）：显示后端给出的原因，并换成最新状态', async () => {
    const toast = vi.spyOn(ElMessage, 'error').mockImplementation(() => ({ close: () => {} }))
    const { wrapper, drawer } = await openPendingEvent()
    expect(drawer.props('event')).toMatchObject({ status: '待复核' })
    const reason = '当前状态不允许执行该操作（当前状态：误报）'
    api.markUncertain.mockRejectedValueOnce(new ApiError(reason, 409, 't', 'STATE_CONFLICT'))
    api.getAiEventDetail.mockResolvedValueOnce({ id: 'AI-E-1', status: '误报' })
    api.getAiEvents.mockClear()

    drawer.vm.$emit('uncertain')
    await flushPromises()

    expect(toast).toHaveBeenCalledWith(reason)
    expect(drawer.props('event')).toMatchObject({ status: '误报' })
    expect(api.getAiEvents).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('其他失败：只提示，不重新读取', async () => {
    vi.spyOn(ElMessage, 'error').mockImplementation(() => ({ close: () => {} }))
    const { wrapper, drawer } = await openPendingEvent()
    api.markUncertain.mockRejectedValueOnce(new ApiError('请求失败：HTTP 500', 500, 't'))
    api.getAiEventDetail.mockClear()

    drawer.vm.$emit('uncertain')
    await flushPromises()

    expect(api.getAiEventDetail).not.toHaveBeenCalled()
    expect(drawer.props('event')).toMatchObject({ status: '待复核' })
    wrapper.unmount()
  })
})
