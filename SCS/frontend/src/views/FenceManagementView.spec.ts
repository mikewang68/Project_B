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
import FenceEditStepper from '@/components/fence/FenceEditStepper.vue'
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

  it('shows dynamic 3-step edit wizard while creating a fence and advances steps as boundary and fields complete', async () => {
    const { wrapper, map, panel, menu } = await render()
    expect(wrapper.findComponent(FenceEditStepper).exists()).toBe(false)

    menu.vm.$emit('create')
    await nextTick()
    const stepper = wrapper.findComponent(FenceEditStepper)
    expect(stepper.exists()).toBe(true)
    expect(stepper.props('pointCount')).toBe(0)
    expect(stepper.props('boundaryValid')).toBe(false)

    // 验证向导组件本身的 3 步状态联动（① 选点闭合 → ② 填写参数 → ③ 校验发布）
    const wizard = shallowMount(FenceEditStepper, {
      props: {
        pointCount: 0,
        boundaryValid: false,
        areaText: '待闭合',
        draft: { name: '', kind: '临时围栏', riskLevel: '一般', teams: '装卸一班', startsAt: '', endsAt: '', bufferDistance: 5 },
      },
      global: { stubs: { ElIcon: true } },
    })
    expect(wizard.get('[data-step="1"]').attributes('data-state')).toBe('active')
    expect(wizard.get('[data-step="2"]').attributes('data-state')).toBe('pending')
    expect(wizard.get('[data-step="3"]').attributes('data-state')).toBe('pending')

    await wizard.setProps({ pointCount: 4, boundaryValid: true, areaText: '225.0 ㎡' })
    expect(wizard.get('[data-step="1"]').attributes('data-state')).toBe('done')
    expect(wizard.get('[data-step="2"]').attributes('data-state')).toBe('active')

    await wizard.setProps({
      draft: { name: '东侧吊装红线', kind: '临时围栏', riskLevel: '一般', teams: '装卸一班', startsAt: '', endsAt: '', bufferDistance: 5 },
    })
    expect(wizard.get('[data-step="1"]').attributes('data-state')).toBe('done')
    expect(wizard.get('[data-step="2"]').attributes('data-state')).toBe('done')
    expect(wizard.get('[data-step="3"]').attributes('data-state')).toBe('active')

    map.vm.$emit('movePoint', square)
    panel.vm.$emit('cancel')
    await nextTick()
    expect(wrapper.findComponent(FenceEditStepper).exists()).toBe(false)
    wizard.unmount()
    wrapper.unmount()
  })

  it('aligns FenceEditStepper step 2 with cadRiskSelected required fields and keeps preview pointCount in sync with metrics (P2-03)', async () => {
    const generated = sitePlan as SitePlanRisks
    const previous = generated.risks
    generated.risks = [
      { id: 'CAD-STEP', name: 'CAD 吊装红线', category: '吊装', note: '核定后使用', aliases: [], partsPct: [[[10, 10], [20, 10], [20, 20], [10, 20]]], holesPct: [] },
    ]
    try {
      const { wrapper, map, panel, menu } = await render()
      menu.vm.$emit('create')
      await nextTick()
      panel.vm.$emit('use-cad-risk', 'CAD-STEP')
      await nextTick()

      const stepper = wrapper.getComponent(FenceEditStepper)
      expect(stepper.props('cadRiskSelected')).toBe(true)
      expect(stepper.props('pointCount')).toBe(4)
      expect(stepper.props('boundaryValid')).toBe(true)

      // 拖动预览变化时，pointCount 与 boundaryValid（metrics）保持同源
      map.vm.$emit('previewPoints', [{ x: 10, y: 10 }, { x: 20, y: 10 }])
      await nextTick()
      expect(stepper.props('pointCount')).toBe(2)
      expect(stepper.props('boundaryValid')).toBe(false)
      map.vm.$emit('previewPoints', null)
      await nextTick()
      expect(stepper.props('pointCount')).toBe(4)
      expect(stepper.props('boundaryValid')).toBe(true)

      // 验证向导组件在 cadRiskSelected=true 时对齐 ensureDraft() 全部必填校验
      const wizard = shallowMount(FenceEditStepper, {
        props: {
          cadRiskSelected: true,
          pointCount: 4,
          boundaryValid: true,
          areaText: '180.0 ㎡',
          draft: {
            name: 'CAD 吊装红线',
            kind: '设备区域',
            riskLevel: '严重',
            teams: '',
            startsAt: '',
            endsAt: '',
            bufferDistance: undefined,
            linkedDeviceIds: ['CRANE-01'],
          },
        },
        global: { stubs: { ElIcon: true } },
      })

      // 即使关联了设备，缺少班组/生效失效时间/缓冲距离时第 2 步不得亮绿
      expect(wizard.get('[data-step="1"]').attributes('data-state')).toBe('done')
      expect(wizard.get('[data-step="2"]').attributes('data-state')).toBe('active')
      expect(wizard.get('[data-step="3"]').attributes('data-state')).toBe('pending')
      expect(wizard.get('[data-step="2"]').text()).toContain('适用班组')
      expect(wizard.get('[data-step="2"]').text()).toContain('生效/失效时间')
      expect(wizard.get('[data-step="2"]').text()).toContain('缓冲距离')

      // 补齐班组和缓冲距离但仍缺时间 -> 仍保持 active 且明确提示时间
      await wizard.setProps({
        draft: {
          name: 'CAD 吊装红线',
          kind: '设备区域',
          riskLevel: '严重',
          teams: '装卸一班',
          startsAt: '2027-01-02 08:00',
          endsAt: '',
          bufferDistance: 5,
          linkedDeviceIds: ['CRANE-01'],
        },
      })
      expect(wizard.get('[data-step="2"]').attributes('data-state')).toBe('active')
      expect(wizard.get('[data-step="2"]').text()).toContain('生效/失效时间')

      // 缓冲距离超出 1~30 区间 -> 仍拦截
      await wizard.setProps({
        draft: {
          name: 'CAD 吊装红线',
          kind: '设备区域',
          riskLevel: '严重',
          teams: '装卸一班',
          startsAt: '2027-01-02 08:00',
          endsAt: '2027-01-02 18:00',
          bufferDistance: 35,
          linkedDeviceIds: ['CRANE-01'],
        },
      })
      expect(wizard.get('[data-step="2"]').attributes('data-state')).toBe('active')
      expect(wizard.get('[data-step="2"]').text()).toContain('缓冲距离')

      // 全部 5 项人工核定字段补齐后 -> 第 2 步亮绿并推进至第 3 步
      await wizard.setProps({
        draft: {
          name: 'CAD 吊装红线',
          kind: '设备区域',
          riskLevel: '严重',
          teams: '装卸一班',
          startsAt: '2027-01-02 08:00',
          endsAt: '2027-01-02 18:00',
          bufferDistance: 5,
          linkedDeviceIds: ['CRANE-01'],
        },
      })
      expect(wizard.get('[data-step="2"]').attributes('data-state')).toBe('done')
      expect(wizard.get('[data-step="3"]').attributes('data-state')).toBe('active')

      wizard.unmount()
      wrapper.unmount()
    } finally {
      generated.risks = previous
    }
  })
})
