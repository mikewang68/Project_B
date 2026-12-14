/**
 * IAM 后端 REST API 封装（context-path: /api/v1/iam）。
 */
import { createClient } from './request'
import type { UserContext } from './scope'
import type { Role, User, FabricIdentityTask } from '@/iam/types'
import type { MenuNode } from '@/iam/menu-tree'
import type { OrgNode } from '@/iam/org-tree'
import type {
  EffectivePermissionView,
  PermissionExplanation,
  PermissionHealthReport,
} from '@/iam/insight'

export const TOKEN_KEY = 'b-iam-token'
const client = createClient({ tokenKey: TOKEN_KEY, prefix: 'iam' })

export interface LoginResult {
  userContext?: UserContext | null
  superAdmin: boolean
  readOnly: boolean
  token: string
  user: User
  roles: Role[]
  permissions: string[]
}

export interface MeResult {
  userContext?: UserContext | null
  readOnly: boolean
  user: { id: string; username: string; name: string }
  roles: Array<Pick<Role, 'id' | 'name' | 'code'>>
  permissions: string[]
  superAdmin: boolean
}

export interface UserUpsertPayload {
  username?: string
  name: string
  phone?: string
  email?: string
  password?: string
  roleIds: string[]
  orgCodes?: string[]
  status: User['status']
}

export interface RoleUpsertPayload {
  name: string
  code?: string
  description?: string
  permCodes?: string[]
  status: Role['status']
}

/** 后端 User 不回传密码，前端表单统一按空串处理 */
function normalizeUser(u: User): User {
  return { ...u, password: '' }
}

export interface NavigationMenuRow {
  stableMenuKey: string
  appCode: string
  parentStableMenuKey: string | null
  normalizedLevel: number
  siblingSortOrder: number
  menuName: string
  projectedDisplayTitle: string
  menuKind: string
  entryMode: string
  entryPath: string
  routePath: string
  pageKey: string
  tabKey: string
  icon: string
  componentPath: string
  groupLabel: string
  visible: number
  enabled: number
  navEligible: number
  featureStatus: string
  unavailableReason: string
  rowVersion: number
  updatedBy: string
  updatedAt: string
  actions?: string[]
  children?: NavigationMenuRow[]
}

export interface NavigationMenuCreatePayload {
  appCode: string
  stableMenuKey: string
  parentStableMenuKey: string
  menuKind: string
  menuName: string
  projectedDisplayTitle?: string
  entryMode?: string
  routePath: string
  entryPath: string
  pageKey?: string
  tabKey?: string
  icon?: string
  componentPath?: string
  groupLabel?: string
}

export interface NavigationMenuUpdatePayload {
  parentStableMenuKey?: string
  rowVersion?: number
  menuName?: string
  projectedDisplayTitle?: string
  entryMode?: string
  entryPath?: string
  routePath?: string
  pageKey?: string
  tabKey?: string
  icon?: string
  componentPath?: string
  groupLabel?: string
  visible?: number
  enabled?: number
  navEligible?: number
  featureStatus?: string
  unavailableReason?: string
}

export interface SelfMenuNode {
  stableMenuKey: string
  menuName: string
  nodeType: string
  entryMode: string
  entryPath: string
  routePath: string
  icon?: string
  sortOrder?: number
  canLaunch?: boolean
  children?: SelfMenuNode[]
}

export interface SelfMenuResponse {
  appCode: string
  displayName: string
  source: string
  items: SelfMenuNode[]
}

export const iamApi = {
  token: client,

  // ---------------- 认证 ----------------
  login: (username: string, password: string) =>
    client.request<LoginResult>('/auth/login', { method: 'POST', body: { username, password }, skipCsrf: true }),
  logout: () => client.request<void>('/auth/logout', { method: 'POST' }),
  me: () => client.request<MeResult>('/auth/me'),

  // ---------------- 用户 ----------------
  listUsers: () => client.request<User[]>('/users').then((list) => list.map(normalizeUser)),
  getUser: (id: string) => client.request<User>(`/users/${id}`).then(normalizeUser),
  createUser: (payload: UserUpsertPayload, key: string) =>
    client.request<User>('/users', { method: 'POST', body: payload, headers: { 'Idempotency-Key': key } }).then(normalizeUser),
  updateUser: (id: string, payload: Partial<UserUpsertPayload>) =>
    client.request<User>(`/users/${id}`, { method: 'PUT', body: payload }).then(normalizeUser),
  deleteUser: (id: string) => client.request<void>(`/users/${id}`, { method: 'DELETE' }),
  toggleUserStatus: (id: string, status: User['status']) =>
    client.request<User>(`/users/${id}/status`, { method: 'PUT', body: { status } }).then(normalizeUser),
  resetPassword: (id: string, newPassword: string) =>
    client.request<void>(`/users/${id}/password`, { method: 'PUT', body: { password: newPassword } }),
  assignUserRoles: (id: string, roleIds: string[]) =>
    client.request<void>(`/users/${id}/roles`, { method: 'PUT', body: { roleIds } }),
  updatePersonnelProfile: (id: string, payload: {
    employeeNo?: string
    jobType?: string
    workArea?: string
    qualificationNo?: string
    qualificationExpireAt?: string
    dutyStatus?: string
    dispatchable?: boolean
    mobileDeviceId?: string
  }) => client.request<Record<string, unknown>>(`/users/${id}/personnel-profile`, { method: 'PUT', body: payload }),
  unlockUser: (id: string) =>
    client.request<{ unlocked: boolean; username: string }>(`/users/${id}/unlock`, { method: 'POST' }),

  identity: (id: string) => client.request<FabricIdentityTask>(`/users/${id}/identity`),
  identityOperation: (id: string, action: 'retry' | 'rotate' | 'revoke', key: string) =>
    client.request<FabricIdentityTask>(`/users/${id}/identity/${action}`, { method: 'POST', headers: { 'Idempotency-Key': key } }),

  // ---------------- 角色 ----------------
  listRoles: () => client.request<Role[]>('/roles'),
  getRole: (id: string) => client.request<Role>(`/roles/${id}`),
  createRole: (payload: RoleUpsertPayload) =>
    client.request<Role>('/roles', { method: 'POST', body: payload }),
  updateRole: (id: string, payload: Partial<RoleUpsertPayload>) =>
    client.request<Role>(`/roles/${id}`, { method: 'PUT', body: payload }),
  deleteRole: (id: string) => client.request<void>(`/roles/${id}`, { method: 'DELETE' }),
  toggleRoleStatus: (id: string, status: Role['status']) =>
    client.request<Role>(`/roles/${id}/status`, { method: 'PUT', body: { status } }),
  assignRolePermissions: (id: string, permCodes: string[]) =>
    client.request<Role>(`/roles/${id}/permissions`, { method: 'PUT', body: { permCodes } }),

  // ---------------- 权限目录 / 组织 ----------------
  permissionTree: () => client.request<MenuNode[]>('/permissions/tree'),
  orgTree: () => client.request<OrgNode[]>('/orgs/tree'),

  // ---------------- 导航菜单维护 ----------------
  navigationMenus: (appCode?: string) =>
    client.request<NavigationMenuRow[]>('/navigation/menus', { query: { appCode } }),
  createNavigationMenu: (payload: NavigationMenuCreatePayload) =>
    client.request<void>('/navigation/menus', { method: 'POST', body: payload }),
  updateNavigationMenu: (stableMenuKey: string, payload: NavigationMenuUpdatePayload) =>
    client.request<NavigationMenuRow>(`/navigation/menus/${encodeURIComponent(stableMenuKey)}`, {
      method: 'PUT',
      body: payload,
    }),
  reorderNavigationMenu: (stableMenuKey: string, direction: 'UP' | 'DOWN') =>
    client.request<void>(`/navigation/menus/${encodeURIComponent(stableMenuKey)}/reorder`, {
      method: 'PUT',
      body: { direction },
    }),
  archiveNavigationMenu: (stableMenuKey: string) =>
    client.request<void>(`/navigation/menus/${encodeURIComponent(stableMenuKey)}`, {
      method: 'DELETE',
    }),
  batchNavigationMenuActions: (stableMenuKey: string, opCodes: string[]) =>
    client.request<string[]>(`/navigation/menus/${encodeURIComponent(stableMenuKey)}/actions/batch`, {
      method: 'POST',
      body: { opCodes },
    }),
  selfMenu: (appCode: string) =>
    client.request<SelfMenuResponse>('/navigation/self-menu', { query: { appCode } }),

  // ---------------- 有效权限 / 权限健康 ----------------
  effectivePermissions: (id: string) =>
    client.request<EffectivePermissionView>(`/users/${id}/effective-permissions`),
  explainPermission: (id: string, code: string) =>
    client.request<PermissionExplanation>(`/users/${id}/permission-explanation`, { query: { code } }),
  permissionHealth: () => client.request<PermissionHealthReport>('/health/permissions'),
}
