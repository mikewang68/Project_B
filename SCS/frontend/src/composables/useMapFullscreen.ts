import { computed, nextTick, onBeforeUnmount, onMounted, shallowRef, type Ref } from 'vue'

/** 当前浏览器不能全屏时将同一张地图移入模态窗口，避开大屏的缩放和父容器裁切。 */
export function useMapFullscreen(canvas: Readonly<Ref<HTMLElement | null>>) {
  const native = shallowRef(false)
  const fallback = shallowRef<HTMLDialogElement | null>(null)
  const expanded = computed(() => native.value || !!fallback.value)
  let returnFocus: HTMLElement | null = null
  function sync() {
    native.value = !!canvas.value && document.fullscreenElement === canvas.value
  }
  function closeDialog() {
    const dialog = fallback.value
    if (!dialog) return
    fallback.value = null
    if (dialog.open) dialog.close()
    void nextTick(() => {
      dialog.remove()
      returnFocus?.focus({ preventScroll: true })
    })
  }
  function exit() {
    if (native.value && document.fullscreenElement === canvas.value) void document.exitFullscreen()
    closeDialog()
  }
  async function toggle() {
    if (expanded.value) return exit()
    const element = canvas.value
    if (!element) return
    if (document.fullscreenEnabled && element.requestFullscreen) {
      try {
        await element.requestFullscreen()
        sync()
        return
      } catch { /* 内嵌浏览器可能禁止独占全屏。 */ }
    }
    if (!canvas.value || fallback.value) return
    returnFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null
    const dialog = document.createElement('dialog')
    dialog.className = 'map-fullscreen-dialog'
    dialog.setAttribute('aria-label', '全屏站场地图')
    dialog.addEventListener('close', closeDialog, { once: true })
    document.body.appendChild(dialog)
    fallback.value = dialog
    await nextTick()
    if (dialog.isConnected && fallback.value === dialog) dialog.showModal()
  }
  onMounted(() => document.addEventListener('fullscreenchange', sync))
  onBeforeUnmount(() => {
    document.removeEventListener('fullscreenchange', sync)
    exit()
  })
  return { expanded, fallback, toggle, exit }
}
