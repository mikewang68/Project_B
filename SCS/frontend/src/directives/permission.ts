import { watch, type ObjectDirective } from 'vue'
import { useAuthStore } from '@/stores/auth'

type PermissionBinding = string | { permission: string; menu: string; action: string; adapted?: boolean; globalManagement?: boolean }
type FormControlElement = HTMLButtonElement | HTMLInputElement | HTMLSelectElement | HTMLTextAreaElement | HTMLFieldSetElement
type State = {
  permission: PermissionBinding
  businessDisabled: boolean
  originalTitle: string | null
  originalPointerEvents: string
  blocker: (event: Event) => void
  stop?: () => void
}
const states = new WeakMap<HTMLElement, State>()
const disabledProp = (value: unknown): boolean => value === '' || Boolean(value)
const FORM_CONTROLS_SELECTOR = 'button, input, select, textarea, fieldset'

function setDescendantControlsBlocked(el: HTMLElement, blocked: boolean): void {
  const controls = el.querySelectorAll<FormControlElement>(FORM_CONTROLS_SELECTOR)
  controls.forEach((ctrl) => {
    if (blocked) {
      if (!ctrl.disabled) {
        ctrl.disabled = true
        ctrl.dataset.permissionParentBlocked = '1'
      }
      ctrl.setAttribute('aria-disabled', 'true')
    } else if (ctrl.dataset.permissionParentBlocked === '1') {
      ctrl.disabled = false
      ctrl.removeAttribute('aria-disabled')
      delete ctrl.dataset.permissionParentBlocked
    }
  })
}

function apply(el: HTMLElement): void {
  const state = states.get(el)
  if (!state) return
  const auth = useAuthStore()
  const permission = state.permission
  const allowed = typeof permission === 'string'
    ? auth.can(permission) && (!auth.user?.readOnly || permission.endsWith(':export') || permission.endsWith(':view'))
    : auth.canAction(permission.menu, permission.action, permission.permission, permission.adapted !== false, permission.globalManagement === true)
  if (!allowed) {
    el.setAttribute('disabled', '')
    el.setAttribute('aria-disabled', 'true')
    el.dataset.permissionBlocked = '1'
    el.style.pointerEvents = 'none'
    el.title = '当前账号未获此操作权限'
    setDescendantControlsBlocked(el, true)
  } else if (el.dataset.permissionBlocked) {
    // Restoring permission must not bypass a pending operation or required confirmation.
    if (!state.businessDisabled) el.removeAttribute('disabled')
    el.removeAttribute('aria-disabled')
    delete el.dataset.permissionBlocked
    el.style.pointerEvents = state.originalPointerEvents
    if (state.originalTitle === null) el.removeAttribute('title')
    else el.title = state.originalTitle
    setDescendantControlsBlocked(el, false)
  }
}

export const permissionDirective: ObjectDirective<HTMLElement, PermissionBinding> = {
  mounted(el, binding, vnode) {
    const blocker = (event: Event): void => {
      if (el.dataset.permissionBlocked !== '1') return
      if (event.type === 'keydown' && event instanceof KeyboardEvent && event.key !== 'Enter' && event.key !== ' ') {
        return
      }
      event.preventDefault()
      event.stopImmediatePropagation()
      event.stopPropagation()
    }
    el.addEventListener('click', blocker, true)
    el.addEventListener('keydown', blocker, true)
    const state: State = {
      permission: binding.value,
      businessDisabled: disabledProp(vnode.props?.disabled),
      originalTitle: el.getAttribute('title'),
      originalPointerEvents: el.style.pointerEvents,
      blocker,
    }
    states.set(el, state)
    const auth = useAuthStore()
    state.stop = watch(() => auth.user, () => apply(el), { immediate: true, deep: true })
  },
  updated(el, binding, vnode) {
    const state = states.get(el)
    if (!state) return
    state.permission = binding.value
    state.businessDisabled = disabledProp(vnode.props?.disabled)
    apply(el)
  },
  unmounted(el) {
    const state = states.get(el)
    if (state) {
      el.removeEventListener('click', state.blocker, true)
      el.removeEventListener('keydown', state.blocker, true)
      state.stop?.()
    }
    states.delete(el)
  },
}
