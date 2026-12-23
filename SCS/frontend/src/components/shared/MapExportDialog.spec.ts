import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { downloadFile } from '@/api/download'
import { captureMap } from './mapSnapshot'
import MapExportDialog from './MapExportDialog.vue'

vi.mock('@/api/download', () => ({ downloadFile: vi.fn() }))
vi.mock('./mapSnapshot', () => ({ captureMap: vi.fn() }))
const picture = { blob: new Blob(['sample'], { type: 'image/png' }), filename: 'map.png', width: 640, height: 320 }

function render() {
  const create = vi.fn(() => 'blob:preview')
  const revoke = vi.fn()
  vi.stubGlobal('URL', { createObjectURL: create, revokeObjectURL: revoke })
  const wrapper = mount(MapExportDialog, { props: { hasPeople: true, surface: document.createElement('div'), ruler: null, caption: '回放' } })
  const dialog = wrapper.get('dialog').element as HTMLDialogElement
  dialog.showModal = () => { dialog.open = true }
  dialog.close = () => { dialog.open = false; dialog.dispatchEvent(new Event('close')) }
  return { wrapper, create, revoke, dialog }
}

afterEach(() => { vi.resetAllMocks(); vi.unstubAllGlobals() })

describe('本地截图预览', () => {
  it('saves only a completed preview, defaults to anonymous and releases replaced images', async () => {
    vi.mocked(captureMap).mockResolvedValue(picture)
    const { wrapper, revoke, dialog } = render()
    wrapper.vm.open()
    expect(wrapper.get('.save').attributes('disabled')).toBeDefined()
    await flushPromises()
    expect(vi.mocked(captureMap).mock.calls[0]![1].includeNames).toBe(false)
    await wrapper.get('input').setValue(true)
    await flushPromises()
    expect(revoke).toHaveBeenCalledWith('blob:preview')
    expect(vi.mocked(captureMap).mock.calls[1]![1].includeNames).toBe(true)
    await wrapper.get('.save').trigger('click')
    expect(downloadFile).toHaveBeenCalledWith(picture.blob, 'map.png')
    dialog.close()
    expect(revoke).toHaveBeenCalledTimes(2)
    wrapper.vm.open()
    await flushPromises()
    expect(vi.mocked(captureMap).mock.calls.at(-1)![1].includeNames).toBe(false)
    wrapper.unmount()
    expect(revoke).toHaveBeenCalledTimes(3)
  })

  it('discards a pending capture on permission change even when reopened', async () => {
    let finish!: (image: typeof picture) => void
    const pending = new Promise<typeof picture>(resolve => { finish = resolve })
    vi.mocked(captureMap).mockReturnValueOnce(pending).mockRejectedValueOnce(new Error('decode'))
    const { wrapper, create } = render()
    wrapper.vm.open()
    wrapper.vm.close()
    wrapper.vm.open()
    finish(picture)
    await flushPromises()
    expect(create).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('未能生成图片')
    expect(wrapper.get('.save').attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })
})
