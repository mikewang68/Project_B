import { apiRequest } from './http'
import type { BackendDictionaryResponse, DictionaryKey } from '@/types/dictionary'

export interface EffectiveConfigResponse {
  projectId: string | null
  regionId: string | null
  subsystemCode: string
  source: string
  values: Record<string, string>
  refreshedAt: string
  configVersion?: number | null
}

export interface ProjectRegionItem {
  projectId: string
  regionId: string
  regionName: string
  regionType: string
  status: string
}

export interface ProjectDirectoryItem {
  projectId: string
  projectName: string
  companyName: string
  status: string
  regions: ProjectRegionItem[]
}

export interface ProjectDirectoryResponse {
  source: string
  activeProjectId: string | null
  activeRegionId: string | null
  projects: ProjectDirectoryItem[]
}

/** 获取基础字典；不传 keys 时后端返回 areas、teams、assignees 全量字典。 */
export function getDictionaries(keys?: readonly DictionaryKey[]): Promise<BackendDictionaryResponse> {
  const query = keys && keys.length > 0 ? `?keys=${encodeURIComponent(keys.join(','))}` : ''
  return apiRequest<BackendDictionaryResponse>(`/meta/dictionaries${query}`)
}

/** 获取当前项目/区域生效的 SYS 分层配置（REGION_SYSTEM > PROJECT > GLOBAL）。 */
export function getEffectiveConfig(params?: {
  projectId?: string
  regionId?: string
}): Promise<EffectiveConfigResponse> {
  const search = new URLSearchParams()
  if (params?.projectId) search.set('projectId', params.projectId)
  if (params?.regionId) search.set('regionId', params.regionId)
  const qs = search.toString()
  return apiRequest<EffectiveConfigResponse>(`/meta/effective-config${qs ? `?${qs}` : ''}`)
}

/** 获取 IAM 动态项目与区域标准目录（已按当前用户范围裁剪）。 */
export function getProjectDirectory(): Promise<ProjectDirectoryResponse> {
  return apiRequest<ProjectDirectoryResponse>('/meta/projects')
}

/** 获取指定项目下的动态区域目录。 */
export function getProjectRegions(projectId: string): Promise<ProjectRegionItem[]> {
  return apiRequest<ProjectRegionItem[]>(`/meta/projects/${encodeURIComponent(projectId)}/regions`)
}
