/**
 * 本地开发（Vite dev，没有 IAM）时使用的完整 SCS 操作权限，
 * 与后端 dev profile 的本地开发用户一致。生产构建不走这份列表。
 */
export const localDevPermissions: string[] = [
  'safety:home:map:view', 'safety:home:map:edit',
  'safety:person:map:view', 'safety:person:config:edit', 'safety:person:detail:execute',
  'safety:fence:list:view', 'safety:fence:edit', 'safety:fence:publish',
  'safety:module:collision:view', 'safety:module:collision:execute',
  'safety:module:ai:view', 'safety:module:ai:edit', 'safety:module:ai:assign',
  'safety:module:ai:model:view', 'safety:module:ai:model:edit', 'safety:module:ai:model:execute',
  'safety:module:alert:view', 'safety:module:alert:handle', 'safety:module:alert:approve', 'safety:module:alert:export',
  'safety:module:rule:view', 'safety:module:rule:edit', 'safety:module:rule:approve', 'safety:module:rule:execute',
  'safety:module:stat:view', 'safety:module:stat:export',
  'safety:module:ops:view', 'safety:module:ops:execute', 'safety:module:ops:export',
  'safety:screen:view', 'safety:mobile:view', 'safety:mobile:execute',
  'safety:event:view', 'safety:work:view', 'safety:sys:view',
]

export const pagePermissions: Record<string,string> = {
  '/overview':'safety:home:map:view','/people':'safety:person:map:view',
  '/fences':'safety:fence:list:view','/devices':'safety:module:collision:view',
  '/ai':'safety:module:ai:view','/ai/models':'safety:module:ai:model:view',
  '/alarms':'safety:module:alert:view','/analytics':'safety:module:stat:view',
  '/rules':'safety:module:rule:view','/operations':'safety:module:ops:view',
  '/operations/interlocks':'safety:module:ops:view','/operations/interlock-nodes':'safety:module:ops:view','/operations/audit-logs':'safety:module:ops:view','/operations/task-review':'safety:module:alert:view',
  '/safety-screen':'safety:screen:view','/mobile':'safety:mobile:view',
}
export function pagePermission(path:string):string|undefined {
  return pagePermissions[path] ?? (path.startsWith('/mobile/') ? pagePermissions['/mobile'] : undefined)
}

const pageMenus: Record<string,string> = {
  '/overview':'SCS:overview', '/people':'SCS:people', '/fences':'SCS:fences',
  '/devices':'SCS:devices', '/ai':'SCS:ai', '/ai/models':'SCS:ai-models',
  '/alarms':'SCS:alarms', '/analytics':'SCS:analytics', '/rules':'SCS:rules',
  '/operations':'SCS:operations', '/safety-screen':'SCS:safety-screen',
  '/operations/interlocks':'SCS:operations','/operations/interlock-nodes':'SCS:operations','/operations/audit-logs':'SCS:operations','/operations/task-review':'SCS:alarms',
  '/mobile':'SCS:mobile-home', '/mobile/home':'SCS:mobile-home', '/mobile/alerts':'SCS:mobile-alerts',
  '/mobile/hazards':'SCS:mobile-alerts',
}
export function pageMenu(path:string):string|undefined {
  const normalized=path.replace(/\/+$/,'')||'/'
  return pageMenus[normalized] ?? (/^\/mobile\/alert\/[^/]+$/.test(normalized)?'SCS:mobile-alerts':undefined)
}

export function ruleActionPermission(action: string): { permission: string; menu: string; action: string } {
  const menu = 'SCS:rules'
  if (['批准', '驳回'].includes(action)) return { permission: 'safety:module:rule:approve', menu, action: 'CONFIRM' }
  if (['发布', '重新下发', '回滚'].includes(action)) return { permission: 'safety:module:rule:execute', menu, action: 'CONFIRM' }
  if (['编辑', '提交评审', '新建版本', '停用'].includes(action)) return { permission: 'safety:module:rule:edit', menu, action: 'EDIT' }
  return { permission: '', menu, action: '' }
}
