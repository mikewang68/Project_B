/**
 * SYS 后端 REST API 封装。
 * - 统一会话通过 SYS 原生 Cookie 恢复，Cookie 写请求校验 CSRF
 * - 保留旧 IAM Bearer 登录兼容；退出按实际会话类型选择平台退出端点
 */
import { createClient } from './request'
import type { DictItem, DictType, SysConfigItem, SysLog, TaskEventItem, TaskSummaryItem } from '@/sys/types'
import type {
  DiagQuery,
  LogDiagnosisReport,
  LogStatistics,
} from '@/sys/insight'

export const TOKEN_KEY = 'b-sys-token'
const client = createClient({ tokenKey: TOKEN_KEY })

export interface LoginResult {
  superAdmin: boolean
  userContext?: { contextVersion: number; menuOperations: Record<string,string[]> }
  readOnly: boolean
  token: string
  user: { id: string; username: string; name: string }
  roles: Array<{ id: string; name: string; code: string }>
  permissions: string[]
}

export interface MeResult {
  userContext?: { contextVersion: number; menuOperations: Record<string,string[]> }
  readOnly: boolean
  user: { id: string; username: string; name: string }
  roles: Array<{ id: string; name: string; code: string }>
  permissions: string[]
  superAdmin: boolean
}

export interface PageResult<T> {
  list: T[]
  total: number
  pageNum: number
  pageSize: number
}

export interface LogQuery {
  kind?: string
  module?: string
  result?: string
  keyword?: string
  begin?: string
  end?: string
}

export interface DictTypePayload {
  code?: string
  name: string
  status: DictType['status']
  remark?: string
}

export interface DictItemPayload {
  typeCode?: string
  label: string
  value: string
  sort: number
  status: DictItem['status']
  tagType?: DictItem['tagType'] | ''
  remark?: string
}

export const sysApi = {
  token: client,

  // ---------------- 认证（IAM 签发，SYS 恢复） ----------------
  passwordLogin: (username: string, password: string) =>
    client.request<{ ok: boolean }>('/sys/auth/sso/password-login', { method: 'POST', body: { username, password }, skipCsrf: true }),
  logout: () => client.request<void>(client.getToken() ? '/iam/auth/logout' : '/sys/auth/sso/logout', { method: 'POST' }),
  me: () => client.request<MeResult>('/sys/auth/me'),
  selfMenu: () =>
    client.request<{ appCode: string; displayName: string; source: string; items: Array<{ stableMenuKey: string; menuName: string; routePath: string; icon?: string; sortOrder?: number }> }>('/sys/auth/self-menu'),
  iamSelfMenu: () =>
    client.request<{ appCode: string; displayName: string; source: string; items: Array<{ stableMenuKey: string; menuName: string; routePath: string; icon?: string; sortOrder?: number }> }>('/iam/navigation/self-menu', { query: { appCode: 'SYS' } }),

  // ---------------- 数据字典：分类 ----------------
  listDictTypes: () => client.request<DictType[]>('/sys/dict/types'),
  createDictType: (payload: DictTypePayload) =>
    client.request<DictType>('/sys/dict/types', { method: 'POST', body: payload }),
  updateDictType: (id: string, payload: DictTypePayload) =>
    client.request<DictType>(`/sys/dict/types/${id}`, { method: 'PUT', body: payload }),
  deleteDictType: (id: string) =>
    client.request<void>(`/sys/dict/types/${id}`, { method: 'DELETE' }),

  // ---------------- 数据字典：字典项 ----------------
  listDictItems: (typeCode?: string) =>
    client.request<DictItem[]>('/sys/dict/items', { query: { typeCode } }),
  exportDict: (typeCode?: string) =>
    client.request<Response>('/sys/dict/export', { query: { typeCode }, raw: true }),
  createDictItem: (payload: DictItemPayload) =>
    client.request<DictItem>('/sys/dict/items', { method: 'POST', body: payload }),
  updateDictItem: (id: string, payload: DictItemPayload) =>
    client.request<DictItem>(`/sys/dict/items/${id}`, { method: 'PUT', body: payload }),
  deleteDictItem: (id: string) =>
    client.request<void>(`/sys/dict/items/${id}`, { method: 'DELETE' }),

  // ---------------- 日志 ----------------
  listLogs: (query: LogQuery = {}) =>
    client.request<PageResult<SysLog>>('/sys/logs', { query: { ...query, pageSize: 10000 } }),
  /** 导出当前筛选日志 CSV（后端生成，带 UTF-8 BOM），返回原始 Response 供前端落盘 */
  exportLogs: (query: LogQuery = {}) =>
    client.request<Response>('/sys/logs/export', { query: { ...query }, raw: true }),

  /** 日志统计概览 */
  logStatistics: (params: DiagQuery = {}) =>
    client.request<LogStatistics>('/sys/logs/statistics', { query: { ...params } }),
  /** 日志智能诊断（规则引擎） */
  logDiagnosis: (params: DiagQuery = {}) =>
    client.request<LogDiagnosisReport>('/sys/logs/diagnosis', { query: { ...params } }),

  // ---------------- 系统配置 ----------------
  listConfigs: () => client.request<SysConfigItem[]>('/sys/configs'),
  effectiveConfigs: (params: { projectId?: string; regionId?: string; subsystemCode?: string } = {}) =>
    client.request<{ projectId?: string | null; regionId?: string | null; subsystemCode?: string | null; count: number; values: Record<string, string>; items: SysConfigItem[]; configVersion?: number }>('/sys/configs/effective', { query: params }),
  businessParams: (params: { projectId?: string; regionId?: string; subsystemCode: string }) =>
    client.request<{ projectId?: string | null; regionId?: string | null; subsystemCode: string; count: number; values: Record<string, string>; items: SysConfigItem[]; configVersion?: number }>('/sys/configs/business-params', { query: params }),
  createConfig: (payload: {
    key: string
    label: string
    group: string
    type: SysConfigItem['type']
    value: string
    options?: string[]
    unit?: string
    remark?: string
    scopeKind?: string
    projectId?: string
    regionId?: string
    subsystemCode?: string
  }) => client.request<SysConfigItem>('/sys/configs', { method: 'POST', body: payload }),
  upsertConfigOverride: (payload: {
    key: string
    value: string
    scopeKind: 'PROJECT' | 'PROJECT_REGION_SHARED' | 'REGION_SYSTEM'
    projectId: string
    regionId?: string
    subsystemCode?: string
  }) => client.request<SysConfigItem>('/sys/configs/override', { method: 'PUT', body: payload }),
  updateConfigItemValue: (id: string, value: string) =>
    client.request<SysConfigItem>(`/sys/configs/item/${encodeURIComponent(id)}`, { method: 'PUT', body: { value } }),
  deleteConfig: (id: string) =>
    client.request<void>(`/sys/configs/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  saveConfigGroup: (group: string, entries: Array<{ key: string; value: string }>) =>
    client.request<{ updated: number }>(`/sys/configs/group/${encodeURIComponent(group)}`, {
      method: 'PUT',
      body: { entries },
    }),
  // ---------------- TaskID 任务操作日志追溯 ----------------
  taskEventTasks: (params: { projectId?: string; regionId?: string; subsystemCode?: string; keyword?: string; limit?: number } = {}) =>
    client.request<TaskSummaryItem[]>('/sys/logs/task-events/tasks', { query: params }),
  taskEventTimeline: (taskId: string, params: { projectId?: string; regionId?: string; subsystemCode?: string } = {}) =>
    client.request<TaskEventItem[]>(`/sys/logs/task-events/tasks/${encodeURIComponent(taskId)}/timeline`, { query: params }),
  exportTaskTimeline: (taskId: string, params: { projectId?: string; regionId?: string } = {}) =>
    client.request<Response>(`/sys/logs/task-events/tasks/${encodeURIComponent(taskId)}/export`, { query: params, raw: true }),
  listProjectsDirectory: () =>
    client.request<Array<{ projectId: string; projectName: string; status: string; regions: Array<{ regionId: string; regionName: string; status: string }> }>>('/sys/configs/project-directory'),

  // ---------------- 动态 AI 运行时密钥加密配置 ----------------
  getAiRuntimeConfig: (params: { scopeKind?: string; projectId?: string; regionId?: string; subsystemCode?: string } = {}) =>
    client.request<{
      scopeKind: string
      projectId?: string | null
      regionId?: string | null
      subsystemCode?: string | null
      hasOverride: boolean
      masterKeyReady: boolean
      enabled: boolean
      provider: string
      baseUrl: string
      model: string
      temperature?: number | null
      maxTokens?: number | null
      timeoutMs?: number | null
      timeoutSeconds?: number | null
      systemPrompt: string
      apiKeyConfigured: boolean
      apiKeyMasked: string
      apiKeyLast4: string
      version: number
      updatedBy?: string | null
      updatedAt?: string | null
      effective?: Record<string, any>
      configuredScopes?: Array<Record<string, any>>
    }>('/sys/ai-runtime/config', { query: params }),
  saveAiRuntimeConfig: (payload: {
    scopeKind: string
    projectId?: string
    regionId?: string
    subsystemCode?: string
    enabled?: boolean
    provider?: string
    baseUrl?: string
    model?: string
    temperature?: number
    maxTokens?: number
    timeoutSeconds?: number
    systemPrompt?: string
    apiKey?: string
    clearApiKey?: boolean
  }) => client.request<Record<string, any>>('/sys/ai-runtime/config', { method: 'PUT', body: payload }),
  deleteAiRuntimeOverride: (params: { scopeKind: string; projectId?: string; regionId?: string; subsystemCode?: string }) =>
    client.request<{ deleted: boolean; version: number }>('/sys/ai-runtime/config', { method: 'DELETE', query: params }),
  testAiRuntimeConfig: (payload: {
    scopeKind?: string
    projectId?: string
    regionId?: string
    subsystemCode?: string
    baseUrl?: string
    model?: string
    apiKey?: string
    timeoutSeconds?: number
  }) => client.request<{ reachable: boolean; httpStatus: number; latencyMs: number; testedUrl: string; modelMatched?: boolean; message: string }>('/sys/ai-runtime/config/test', { method: 'POST', body: payload }),
}
