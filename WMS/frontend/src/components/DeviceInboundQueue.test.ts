import { afterEach, expect, it, vi } from 'vitest'
import { flushPromises, shallowMount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import type { DeviceInboundItem } from '@/api/stockin'
import DeviceInboundQueue from './DeviceInboundQueue.vue'

const mocks = vi.hoisted(() => ({ list: vi.fn(), confirm: vi.fn() }))
vi.mock('@/api/stockin', () => ({ listDeviceInbound: mocks.list, confirmDeviceScan: mocks.confirm }))

const unmatched: DeviceInboundItem = {
  eventId: 'unmatched', label: 'SCAN-1', observedAt: '2026-11-19T01:00:00Z', status: 'WAITING_MATCH',
  reason: '当前仓库和货主下没有匹配的待收货明细', candidates: [], scale: null, orderId: null, orderCode: null, operationCode: null,
}
const matched: DeviceInboundItem = {
  ...unmatched, eventId: 'matched', label: 'SCAN-2', status: 'WAITING_CONFIRMATION', reason: null,
  candidates: [
    { orderId: 3, orderCode: 'R-3', lineId: 31, lineNo: 1, goodName: 'H 型钢', unit: '捆',
      batchCode: 'B-01', remainingQty: 2, preferredLocationCode: 'STAGE' },
    { orderId: 4, orderCode: 'R-4', lineId: 41, lineNo: 1, goodName: 'H 型钢', unit: '捆',
      batchCode: 'B-01', remainingQty: 1, preferredLocationCode: 'STAGE-2' },
  ],
}
let wrapper: VueWrapper | undefined
afterEach(() => { wrapper?.unmount(); vi.resetAllMocks() })

it('keeps unmatched scans and only posts to the selected eligible receipt line', async () => {
  const received: DeviceInboundItem = { ...matched, status: 'RECEIVED', candidates: [], orderId: 4,
    orderCode: 'R-4', operationCode: 'IR-1' }
  mocks.list.mockResolvedValueOnce({ deviceId: 'SIM-TEST', items: [unmatched, matched], hasMore: false })
    .mockResolvedValueOnce({ deviceId: 'SIM-TEST', items: [unmatched, received], hasMore: false })
  mocks.confirm.mockResolvedValue({ eventId: matched.eventId, operationCode: 'IR-1', scaleEventId: null })
  wrapper = shallowMount(DeviceInboundQueue, {
    props: { canConfirm: true, locations: [{ code: 'STAGE-2', name: '收货区' }] },
    global: { plugins: [ElementPlus], renderStubDefaultSlot: true, stubs: { ElTableColumn: { template: '<div />' } } },
  })
  await flushPromises()
  const vm = wrapper.vm as unknown as {
    openReceipt: (item: DeviceInboundItem) => void; chooseLine: (id: number) => void; confirm: () => Promise<void>
  }
  vm.openReceipt(unmatched)
  await vm.confirm()
  vm.openReceipt(matched)
  await vm.confirm()
  expect(mocks.confirm).not.toHaveBeenCalled()
  vm.chooseLine(41)
  await vm.confirm()
  expect(mocks.confirm).toHaveBeenCalledExactlyOnceWith(4, { eventId: matched.eventId, lineId: 41, locationCode: 'STAGE-2' })
  expect(wrapper.findComponent({ name: 'ElTable' }).props('data')).toEqual([unmatched, received])
})
