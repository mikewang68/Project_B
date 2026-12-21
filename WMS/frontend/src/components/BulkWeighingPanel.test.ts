import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { flushPromises, shallowMount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import BulkWeighingPanel from './BulkWeighingPanel.vue'
import type { WeighingTicket } from '../api/weighing'

const api = vi.hoisted(() => ({ load: vi.fn(), post: vi.fn(), confirm: vi.fn() }))
vi.mock('../api/weighing', () => ({ loadOrderWeighing: api.load, confirmWeighing: api.post }))
vi.mock('element-plus', async (importOriginal) => {
  const original = await importOriginal<typeof import('element-plus')>()
  return { ...original, ElMessageBox: { confirm: api.confirm }, ElMessage: { success: vi.fn() } }
})

let panel: VueWrapper | undefined
beforeEach(() => {
  vi.resetAllMocks()
  api.load.mockResolvedValue({ authorizedSources: ['FIX-SCALE'], postings: [] })
})
afterEach(() => panel?.unmount())

function mountPanel(canConfirm = true) {
  return shallowMount(BulkWeighingPanel, {
    props: { module: 'stockin', orderId: 8, canConfirm,
      lines: [{ id: 19, lineNo: 1, goodCode: 'ASH', goodName: '粉煤灰' }] },
    global: { plugins: [ElementPlus], renderStubDefaultSlot: true,
      stubs: { ElTableColumn: { template: '<div />' } } },
  })
}

it('shows the configuration status and hides the posting form while no source is authorized', async () => {
  api.load.mockResolvedValue({ authorizedSources: [], postings: [] })
  panel = mountPanel()
  await flushPromises()
  expect(panel.text()).toContain('尚未配置')
  expect(panel.findComponent({ name: 'ElForm' }).exists()).toBe(false)
  expect(api.post).not.toHaveBeenCalled()
})

it('sends the original ticket only after an operator confirms the displayed net weight', async () => {
  panel = mountPanel()
  await flushPromises()
  const view = panel.vm as unknown as { form: WeighingTicket; submit: () => Promise<void> }
  Object.assign(view.form, { ticketNo: 'IN-001', vehicleRef: 'FIX-CAR', locationCode: 'STAGE',
    measuredAt: '2026-01-01T10:00:00', grossKg: 30125, tareKg: 10000 })
  api.confirm.mockRejectedValueOnce('cancel')
  await view.submit()
  expect(api.confirm).toHaveBeenCalledWith(expect.stringContaining('20.125 吨'), expect.any(String), expect.any(Object))
  expect(api.post).not.toHaveBeenCalled()

  api.confirm.mockResolvedValueOnce('confirm')
  api.post.mockResolvedValueOnce({ operationCode: 'IR-FIX' })
  await view.submit()
  expect(api.post).toHaveBeenCalledExactlyOnceWith('stockin', 8, expect.objectContaining({
    lineId: 19, sourceCode: 'FIX-SCALE', ticketNo: 'IN-001', grossKg: 30125, tareKg: 10000,
  }))
  expect(panel.emitted('posted')).toHaveLength(1)
})
