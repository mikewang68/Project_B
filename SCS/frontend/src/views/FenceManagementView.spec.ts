import { flushPromises, shallowMount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { ElMessage } from 'element-plus/es'
import { mapFence } from '@/adapters/fence'
import { fenceApi } from '@/api/fences'
import { sharedLiveSocket } from '@/api/live'
import { sitePlan } from '@/generated/sitePlan'
import type { CadRisk } from '@/types/sitePlan'
import FenceDetailPanel from '@/components/fence/FenceDetailPanel.vue'
import FenceList from '@/components/fence/FenceList.vue'
import SafetyMapCanvas from '@/components/shared/SafetyMapCanvas.vue'
import FenceManagementView from './FenceManagementView.vue'

const square = [{ x: 5, y: 5 }, { x: 20, y: 5 }, { x: 20, y: 20 }, { x: 5, y: 20 }]
const fence = mapFence({ id: 'FENCE-1', name: '测试区域', polygon: square })
type SitePlanRisks = typeof sitePlan & { risks: CadRisk[] }

async function render() {
  vi.spyOn(sharedLiveSocket, 'connect').mockImplementation(() => {})
  const live = vi.spyOn(sharedLiveSocket, 'onMessage').mockReturnValue(() => {})
  const list = vi.spyOn(fenceApi, 'list').mockResolvedValue([fence])
  const update = vi.spyOn(fenceApi, 'update').mockResolvedValue(fence)
  const create = vi.spyOn(fenceApi, 'create').mockResolvedValue(fence)
  const wrapper = shallowMount(FenceManagementView, { global: { stubs: { ElIcon: true } } })
  await flushPromises()
  const map = wrapper.getComponent(SafetyMapCanvas)
  const panel = wrapper.getComponent(FenceDetailPanel)
  const menu = wrapper.getComponent(FenceList)
  return { wrapper, map, panel, menu, update, create, list, refresh: () => live.mock.calls[0]![0]({ type: 'fence.changed' }) }
}

afterEach(() => {
  ElMessage.closeAll()
  vi.restoreAllMocks()
})

describe('FenceManagementView draft', () => {
  it('keeps previews out of history, synchronizes selection and applies metres once', async () => {
    const { wrapper, map, panel } = await render()
    panel.vm.$emit('edit')
    panel.vm.$emit('update:snapMode', 'edge')
    map.vm.$emit('selectVertex', 0)
    await nextTick()
    expect(map.props('snapMode')).toBe('edge')
    expect(panel.props('selectedVertexIndex')).toBe(0)
    const original = panel.props('geometryMetrics')
    map.vm.$emit('previewPoints', square.slice(0, 3))
    await nextTick()
    expect(panel.props('geometryMetrics')?.area).toBeCloseTo(original!.area / 2)
    expect(map.props('editPoints')).toEqual(square)
    map.vm.$emit('previewPoints', null)
    panel.vm.$emit('nudge', 13.3, 4.2)
    await nextTick()
    expect(map.props('editPoints')?.[0]).toEqual({ x: 6, y: 4 })
    panel.vm.$emit('nudge', -1000, 0)
    map.vm.$emit('undoPoint')
    await nextTick()
    expect(map.props('editPoints')).toEqual(square)
    expect(panel.props('geometryMetrics')).toEqual(original)
    await wrapper.get('.clear-point-button').trigger('click')
    expect(map.props('selectedVertexIndex')).toBeNull()
    map.vm.$emit('undoPoint')
    await nextTick()
    expect(map.props('selectedVertexIndex')).toBe(0)
    panel.vm.$emit('cancel')
    await nextTick()
    expect(map.props('selectedVertexIndex')).toBeNull()
    expect(map.props('snapMode')).toBe('auto')
    wrapper.unmount()
  })

  it('undoes clear, add and move in order, then removes the last existing point', async () => {
    const { wrapper, map, panel } = await render()
    panel.vm.$emit('edit')
    await nextTick()
    const moved = [{ x: 1, y: 5 }, ...square.slice(1)]
    const added = { x: 3, y: 9 }
    map.vm.$emit('movePoint', moved)
    map.vm.$emit('mapPoint', added)
    await nextTick()
    await wrapper.get('.clear-point-button').trigger('click')
    expect(map.props('editPoints')).toEqual([])
    expect(map.props('canUndo')).toBe(true)
    for (const expected of [[...moved, added], moved, square, square.slice(0, -1)]) {
      map.vm.$emit('undoPoint')
      await nextTick()
      expect(map.props('editPoints')).toEqual(expected)
    }
    expect(fence.polygon).toEqual(square)
    wrapper.unmount()
  })

  it('defers live reloads, preserves a new draft and resets history at the end of editing', async () => {
    const { wrapper, map, panel, menu, list, refresh } = await render()
    menu.vm.$emit('create')
    map.vm.$emit('mapPoint', square[0]!)
    refresh()
    refresh()
    await flushPromises()
    expect(list).toHaveBeenCalledTimes(1)
    expect(map.props('selectedFenceId')).toBe('')
    expect(map.props('editPoints')).toEqual([square[0]])
    panel.vm.$emit('cancel')
    await flushPromises()
    expect(list).toHaveBeenCalledTimes(2)
    expect(map.props('canUndo')).toBe(false)
    wrapper.unmount()
  })

  it('blocks crossing outlines before saving and review, then accepts a simple concave boundary', async () => {
    const { wrapper, map, panel, update } = await render()
    panel.vm.$emit('edit')
    await nextTick()
    map.vm.$emit('movePoint', [square[0]!, square[2]!, square[1]!, square[3]!])
    panel.vm.$emit('save')
    panel.vm.$emit('review')
    await flushPromises()
    expect(update).not.toHaveBeenCalled()
    expect(map.props('editing')).toBe(true)
    const concave = [...square.slice(0, 3), { x: 13, y: 13 }, square[3]!]
    map.vm.$emit('movePoint', concave)
    panel.vm.$emit('review')
    await flushPromises()
    expect(update).toHaveBeenCalledWith(fence.id, expect.objectContaining({ submitReview: true, polygon: concave }))
    expect(map.props('canUndo')).toBe(false)
    wrapper.unmount()
  })

  it('offers only eligible CAD risk faces for a new draft and requires manual fields', async () => {
    const generated = sitePlan as SitePlanRisks
    const previous = generated.risks
    generated.risks = [
      { id: 'CAD-OK', name: 'CAD 可用面', category: '吊装', note: '核定后使用', aliases: [], partsPct: [[[10, 10], [20, 10], [20, 20], [10, 20]]], holesPct: [] },
      { id: 'CAD-LINE', name: 'CAD 股道线', category: '铁路', note: '仅中心线', aliases: [], partsPct: [[[10, 10], [20, 10]]], holesPct: [] },
      { id: 'CAD-HOLE', name: 'CAD 带孔面', category: '作业', note: '包含孔洞', aliases: [], partsPct: [[[30, 10], [40, 10], [40, 20], [30, 20]]], holesPct: [[[33, 13], [37, 13], [37, 17], [33, 17]]] },
      { id: 'CAD-ASSOCIATED', name: '已有关联面', category: '作业', note: '已关联', aliases: [], partsPct: [[[50, 10], [60, 10], [60, 20], [50, 20]]], holesPct: [], fenceId: fence.id },
      { id: 'CAD-CROSSED', name: 'CAD 自交面', category: '作业', note: '边界自交', aliases: [], partsPct: [[[70, 10], [80, 20], [80, 10], [70, 20]]], holesPct: [] },
    ]
    try {
      const { wrapper, map, panel, menu, create } = await render()
      menu.vm.$emit('create')
      await nextTick()
      const available = panel.props('cadRisks') as CadRisk[]
      expect(available.map(risk => risk.id)).toEqual(['CAD-OK'])
      panel.vm.$emit('use-cad-risk', 'CAD-OK')
      await nextTick()
      expect(map.props('editPoints')).toEqual([{ x: 10, y: 10 }, { x: 20, y: 10 }, { x: 20, y: 20 }, { x: 10, y: 20 }])
      expect(panel.props('draft')).toEqual(expect.objectContaining({ name: 'CAD 可用面', teams: '', startsAt: '', endsAt: '', bufferDistance: undefined }))
      panel.vm.$emit('save')
      await flushPromises()
      expect(create).not.toHaveBeenCalled()
      wrapper.unmount()
    } finally {
      generated.risks = previous
    }
  })
})
