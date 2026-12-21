import { getCurrentInstance, inject, onScopeDispose, watch, type Ref } from 'vue'
import { routeLocationKey } from 'vue-router'
import { mapAreas } from '@/adapters/mapSearch'
import { sitePlan } from '@/generated/sitePlan'
import { useAuthStore } from '@/stores/auth'
import { layerNames, type MapLayer, type MapLayers } from '@/types/mapLocation'
import type { useMapViewport } from './useMapViewport'

type Viewport = ReturnType<typeof useMapViewport>
type View = Viewport['view']['value']
interface Memory extends View {
  coordinateVersion: string
  scope: string
  layers: MapLayers
  areaCode: string
  view25d?: boolean
}

const layerKeys = Object.keys(layerNames) as MapLayer[]
const validArea = (code: unknown): code is string => code === '' || mapAreas.some(area => area.id === code)

// 同步生成本地命名空间，避免把原始账号和权限表写入存储。指纹不用于授权。
function fingerprint(parts: unknown[]) {
  const text = JSON.stringify(parts)
  let hash = 0xcbf29ce484222325n
  for (let i = 0; i < text.length; i++) {
    hash = BigInt.asUintN(64, (hash ^ BigInt(text.charCodeAt(i))) * 0x100000001b3n)
  }
  return hash.toString(16)
}

function validMemory(value: unknown, scope: string, maxZoom: number): value is Memory {
  if (!value || typeof value !== 'object') return false
  const keys = Object.keys(value)
  if (keys.length !== 7 && !(keys.length === 8 && 'view25d' in value)) return false
  const saved = value as Memory
  const { zoom, x, y, layers } = saved
  if (saved.coordinateVersion !== sitePlan.coordinateVersion || saved.scope !== scope || !validArea(saved.areaCode)) return false
  if ('view25d' in saved && typeof saved.view25d !== 'boolean') return false
  if (![zoom, x, y].every(Number.isFinite) || zoom < 1 || zoom > maxZoom) return false
  const edge = 0.5 / zoom
  return x >= edge && x <= 1 - edge && y >= edge && y <= 1 - edge
    && !!layers && typeof layers === 'object' && Object.keys(layers).length === layerKeys.length
    && layerKeys.every(key => typeof layers[key] === 'boolean')
}

function readMemory(key: string, scope: string, maxZoom: number) {
  let raw: string | null
  try { raw = window.localStorage.getItem(key) } catch { return }
  if (raw === null) return
  try {
    if (raw.length <= 2048) {
      const saved: unknown = JSON.parse(raw)
      // 旧版只保存部分图层。补齐新键后仍按完整白名单校验。
      if (saved && typeof saved === 'object' && 'layers' in saved && saved.layers
        && typeof saved.layers === 'object') {
        if (!('risks' in saved.layers)) Object.assign(saved.layers, { risks: true })
        if (!('railTracks' in saved.layers)) Object.assign(saved.layers, { railTracks: false })
      }
      if (validMemory(saved, scope, maxZoom)) return saved
    }
  } catch { /* 记录已损坏，和过期的底图版本一并清理。 */ }
  try { window.localStorage.removeItem(key) } catch { /* 只读存储 */ }
}

export function useMapMemory(
  viewport: ReturnType<typeof useMapViewport>,
  layers: MapLayers,
  areaCode: Ref<string>,
  suspended: () => boolean = () => false,
  onScopeChange?: () => void,
  view25d?: Ref<boolean>,
) {
  // getActivePinia() 在独立挂载时可能退回到另一个应用的全局实例。
  const pinia = getCurrentInstance()?.appContext.config.globalProperties.$pinia
  if (!pinia || typeof window === 'undefined') return
  const auth = useAuthStore(pinia)
  const route = inject(routeLocationKey, null)
  const defaults = Object.fromEntries(layerKeys.map(key => [key, layers[key]])) as MapLayers
  const default25d = view25d ? view25d.value : false
  const overview = { zoom: 1, x: 0.5, y: 0.5 }
  let memory: Memory | undefined
  let storageKey = ''
  let timer: ReturnType<typeof setTimeout> | undefined

  function flush() {
    if (timer === undefined) return
    clearTimeout(timer)
    timer = undefined
    if (!memory || !validMemory(memory, memory.scope, viewport.maxZoom)) return
    try { window.localStorage.setItem(storageKey, JSON.stringify(memory)) } catch { /* 禁用存储或超额 */ }
  }
  function schedule() {
    clearTimeout(timer)
    timer = setTimeout(flush, 250)
  }

  function accountPage() {
    const user = auth.user
    if (!user?.id?.trim() || (route && !auth.canPage(route.path))) return ''
    return `scs:map:v1:${fingerprint([user.id, route ? String(route.name ?? route.path) : 'standalone'])}`
  }
  function permissionScope() {
    const user = auth.user
    if (!user) return ''
    const menus = user.menuOperations
    return fingerprint([user.id, route?.name ?? route?.path, user.authorizationVersion, user.readOnly,
      user.centralAdminLevel, user.scopedRealtime, user.permissions?.slice().sort(),
      menus && Object.keys(menus).sort().map(key => [key, menus[key]?.slice().sort()])])
  }

  // 只比较稳定标识。周期性刷新 /auth/me 不打断拖动，切换身份时先按旧键写完旧快照。
  watch([accountPage, permissionScope], ([key, scope], previous) => {
    flush()
    memory = undefined
    if (previous.length) onScopeChange?.()
    storageKey = key
    const saved = key ? readMemory(key, scope, viewport.maxZoom) : undefined
    if (previous.length || saved) {
      Object.assign(layers, saved?.layers ?? defaults)
      areaCode.value = saved?.areaCode ?? ''
      if (view25d && (previous.length || saved?.view25d !== undefined)) {
        view25d.value = saved?.view25d ?? default25d
      }
      if (previous.length || !suspended()) viewport.restore(saved ?? overview)
    }
    if (key) memory = saved ?? {
      ...overview, layers: { ...defaults }, areaCode: '', coordinateVersion: sitePlan.coordinateVersion, scope,
      ...(view25d ? { view25d: view25d.value } : {}),
    }
  }, { immediate: true, flush: 'sync' })

  // 临时定位结束后，单独切换图层或分区也不能把临时坐标带入手动视野。
  watch(viewport.view, ({ zoom, x, y }) => {
    if (!memory || suspended()) return
    Object.assign(memory, { zoom, x, y, areaCode: validArea(areaCode.value) ? areaCode.value : '' })
    schedule()
  }, { flush: 'sync' })
  for (const key of layerKeys) {
    watch(() => layers[key], visible => {
      if (!memory || suspended()) return
      memory.layers[key] = visible
      schedule()
    }, { flush: 'sync' })
  }
  watch(areaCode, code => {
    if (!memory || suspended() || !validArea(code)) return
    memory.areaCode = code
    schedule()
  }, { flush: 'sync' })
  if (view25d) {
    watch(view25d, enabled => {
      if (!memory || suspended()) return
      memory.view25d = enabled
      schedule()
    }, { flush: 'sync' })
  }

  window.addEventListener('pagehide', flush)
  onScopeDispose(() => {
    window.removeEventListener('pagehide', flush)
    flush()
  })
}
