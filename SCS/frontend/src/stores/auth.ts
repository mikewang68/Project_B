import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { getCurrentUser } from '@/api/auth'
import { ApiError } from '@/api/http'
import type { CurrentUser } from '@/types/auth'
import { sharedLiveSocket } from '@/api/live'
import { localDevPermissions, pageMenu, pagePermission } from '@/permissions'

// 本地开发（vite dev）没有 IAM：/auth/me 不可用时直接用本地开发身份，不再拦到登录页 / /forbidden。
// 生产构建 MODE 为 production，单元测试为 test，都不会命中。
const localDevAuthBypass = import.meta.env.MODE === 'development'
const localDevUser: CurrentUser = {
  id: 'USR-001',
  name: '李娜',
  role: '安全员',
  team: '安全管理组',
  shift: '夜班',
  online: true,
  permissions: localDevPermissions,
  readOnly: false,
  csrfToken: '',
  authorizationVersion: '',
  menuOperations: null,
  centralAdminLevel: null,
  scopedRealtime: false,
  simulatorEnabled: true,
}

export const useAuthStore = defineStore('auth', () => {
  const user = ref<CurrentUser | null>(null)
  const loading = ref(false)
  const loaded = ref(false)
  const error = ref<string | null>(null)
  const lastLoadedAt = ref<string | null>(null)
  let inflight: Promise<CurrentUser | null> | null = null
  // 会话代际：clear() 自增。登出后迟到的 /auth/me 响应据此丢弃，防止会话被"复活"。
  let generation = 0

  const displayName = computed(() => user.value?.name ?? '')
  const roleLabel = computed(() => user.value?.role ?? '')
  const team = computed(() => user.value?.team ?? '')
  const shift = computed(() => user.value?.shift ?? null)
  const activeProjectId = computed(() => user.value?.activeProjectId ?? null)
  const activeRegionId = computed(() => user.value?.activeRegionId ?? null)
  const scopeMode = computed(() => user.value?.scopeMode ?? null)
  const allowedScopes = computed(() => user.value?.allowedScopes ?? [])
  const simulatorEnabled = computed(() =>
    user.value?.simulatorEnabled ?? (import.meta.env.MODE !== 'production'),
  )
  const readonlyActions = new Set(['VIEW', 'DOWNLOAD', 'EXPORT', 'AUDIT_VERIFY'])
  const canAction = (menu:string, action:string, nativePermission:string, adapted=true, globalManagement=false):boolean => {
    const current=user.value
    if (!current?.permissions?.includes(nativePermission)) return false
    if (current.readOnly && !readonlyActions.has(action)) return false
    if (current.menuOperations != null && globalManagement && current.centralAdminLevel !== 'L1_SUPER') return false
    return current.menuOperations == null || adapted && current.menuOperations[menu]?.includes(action) === true
  }
  const canPage = (path:string):boolean => {
    const normalized=path.replace(/\/+$/,'')||'/'
    const permission=pagePermission(normalized), menu=pageMenu(normalized)
    return !!permission && !!menu && canAction(menu,'VIEW',permission)
  }
  const can = (permission:string):boolean => {
    const current=user.value
    const groups: Record<string,string[]> = {
      'safety:sys:view':['/rules','/operations'],
      'safety:work:view':['/people','/fences','/devices','/ai','/ai/models'],
      'safety:event:view':['/alarms','/analytics'],
    }
    if (current?.menuOperations!=null && groups[permission]) return groups[permission].some(canPage)
    if (!current?.permissions?.includes(permission)) return false
    if (current.menuOperations == null) return true
    if (permission === 'safety:mobile:view') {
      return (['SCS:mobile-home', 'SCS:mobile-alerts'] as const)
        .some(menu => canAction(menu, 'VIEW', permission))
    }
    if (permission === 'safety:module:ai:model:edit') {
      return (['EDIT', 'CONFIRM'] as const)
        .some(action => canAction('SCS:ai-models', action, permission, true, true))
    }
    const mappings: Record<string,[string,string[]]> = {
      'safety:module:rule:view':['SCS:rules',['VIEW']],
      'safety:module:rule:edit':['SCS:rules',['ADD','EDIT']],
      'safety:module:rule:approve':['SCS:rules',['CONFIRM']],
      'safety:module:rule:execute':['SCS:rules',['CONFIRM']],
      'safety:fence:list:view':['SCS:fences',['VIEW']],
      'safety:fence:edit':['SCS:fences',['ADD','EDIT']],
      'safety:fence:publish':['SCS:fences',['CONFIRM']],
      'safety:home:map:view':['SCS:overview',['VIEW']],
      'safety:home:map:edit':['SCS:overview',['EDIT','CONFIRM']],
      'safety:person:map:view':['SCS:people',['VIEW']],
      'safety:person:config:edit':['SCS:people',['EDIT']],
      'safety:person:detail:execute':['SCS:people',['CONFIRM']],
      'safety:module:collision:view':['SCS:devices',['VIEW']],
      'safety:module:collision:execute':['SCS:devices',['CONFIRM']],
      'safety:module:ai:view':['SCS:ai',['VIEW']],
      'safety:module:ai:edit':['SCS:ai',['EDIT']],
      'safety:module:ai:assign':['SCS:ai',['EDIT']],
      'safety:module:ai:model:view':['SCS:ai-models',['VIEW']],
      'safety:module:ai:model:execute':['SCS:ai-models',['FAULT_ALARM','VIEW']],
      'safety:module:alert:view':['SCS:alarms',['VIEW']],
      'safety:module:alert:handle':['SCS:alarms',['EDIT']],
      'safety:module:alert:approve':['SCS:alarms',['CONFIRM']],
      'safety:module:alert:export':['SCS:alarms',['EXPORT']],
      'safety:module:stat:view':['SCS:analytics',['VIEW']],
      'safety:module:stat:export':['SCS:analytics',['EXPORT']],
      'safety:module:ops:view':['SCS:operations',['VIEW']],
      'safety:module:ops:execute':['SCS:operations',['CONFIRM']],
      'safety:module:ops:export':['SCS:operations',['EXPORT']],
      'safety:screen:view':['SCS:safety-screen',['VIEW']],
      'safety:mobile:execute':['SCS:mobile-alerts',['CONFIRM','EDIT']],
    }
    const mapped=mappings[permission]
    return !!mapped && mapped[1].some(action=>canAction(mapped[0],action,permission))
  }
  function clear():void {
    generation++
    sharedLiveSocket.setEnabled(false)
    user.value=null; loaded.value=false
  }

  function setCurrentUser(nextUser: CurrentUser): void {
    sharedLiveSocket.setEnabled(nextUser.menuOperations == null || nextUser.scopedRealtime === true)
    user.value = nextUser
    loaded.value = true
    error.value = null
    lastLoadedAt.value = new Date().toISOString()
  }

  async function ensureLoaded(force = false): Promise<CurrentUser | null> {
    if (!force && loaded.value) return user.value
    if (inflight) return inflight

    loading.value = true
    error.value = null
    const currentGeneration = generation
    inflight = getCurrentUser()
      .then((nextUser) => {
        if (currentGeneration !== generation) return null
        setCurrentUser(nextUser)
        return nextUser
      })
      .catch((err: unknown) => {
        if (currentGeneration !== generation) return null
        if (localDevAuthBypass) {
          setCurrentUser(localDevUser)
          return user.value
        }
        // 仅认证失效（401）才清会话；网络中断/超时/5xx 等瞬时故障保留已有会话，避免误登出
        if (err instanceof ApiError && err.status === 401) {
          sharedLiveSocket.setEnabled(false)
          user.value = null
          loaded.value = false
        }
        error.value = err instanceof Error ? err.message : '当前用户加载失败'
        return null
      })
      .finally(() => {
        loading.value = false
        inflight = null
      })

    return inflight
  }

  function refresh(): Promise<CurrentUser | null> {
    return ensureLoaded(true)
  }

  return {
    user,
    loading,
    loaded,
    error,
    lastLoadedAt,
    displayName,
    roleLabel,
    team,
    shift,
    activeProjectId,
    activeRegionId,
    scopeMode,
    allowedScopes,
    simulatorEnabled,
    ensureLoaded,
    refresh,
    can,
    canPage,
    canAction,
    clear,
    setCurrentUser,
  }
})
