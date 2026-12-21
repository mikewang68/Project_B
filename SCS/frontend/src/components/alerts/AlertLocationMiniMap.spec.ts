import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import AlertLocationMiniMap from './AlertLocationMiniMap.vue'
import { overviewApi } from '@/api/overview'
import type { AlertEvent } from '@/types/alert'

const canPage = vi.hoisted(() => vi.fn<(path: string) => boolean>())
vi.mock('@/stores/auth', () => ({ useAuthStore: () => ({ canPage }) }))
vi.mock('@/api/overview', () => ({ overviewApi: { getMap: vi.fn() } }))

const collisionAlert = {
  id: 'ALM-20261217-003',
  title: '转运车辆 07 距离翻箱机 02 过近',
  risk: '严重',
  area: '翻箱机区',
  target: '转运车辆 07 / 翻箱机 02',
  dedupKey: 'COLLISION:VEH-07:TIP-02',
  source: '设备防碰撞',
  status: '待确认',
} as unknown as AlertEvent

describe('AlertLocationMiniMap', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    canPage.mockReturnValue(true)
  })

  it('skips overview map fetch when account lacks /overview permission and falls back to zone schematic', async () => {
    canPage.mockReturnValue(false)
    const wrapper = mount(AlertLocationMiniMap, {
      props: { alert: collisionAlert },
      global: { stubs: { SitePlanLayer: true } },
    })
    await flushPromises()
    expect(overviewApi.getMap).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('按告警所属区域示意 · 翻箱机区')
    expect(wrapper.find('.alert-mini-location__btn').exists()).toBe(false)
  })

  it('pins live equipment positions and emits locate when permitted', async () => {
    vi.mocked(overviewApi.getMap).mockResolvedValueOnce({
      baseDemo: true,
      liveOverlay: true,
      people: [],
      fences: [],
      equipment: [
        { id: 'VEH-07', name: '转运车辆 07', type: 'vehicle', state: 'danger', x: 43.7, y: 65.1 },
        { id: 'TIP-02', name: '翻箱机 02', type: 'tipper', state: 'danger', x: 37.5, y: 86.5 },
      ],
    })
    const wrapper = mount(AlertLocationMiniMap, {
      props: { alert: collisionAlert },
      global: { stubs: { SitePlanLayer: true } },
    })
    await flushPromises()
    expect(overviewApi.getMap).toHaveBeenCalledTimes(1)
    expect(wrapper.findAll('.minimap-marker')).toHaveLength(2)
    await wrapper.get('.alert-mini-location__btn').trigger('click')
    expect(wrapper.emitted('locate')).toHaveLength(1)
  })
})
