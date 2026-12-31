<script setup lang="ts">
import { reactive, ref, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { sysApi } from '@/api/sys'
import { useSysStore } from '@/stores/sys'
import { useAuthStore } from '@/stores/auth'
import type { ConfigType, SysConfigItem } from '@/sys/types'
import {
  CONFIG_TABS,
  filterConfigsForTab,
  isLongTextConfig,
  isVideoMappingsJsonKey,
  missingPresetsForTab,
  numberBoundsForConfig,
  syncCameraMappingsToTotalCount,
  validateConfigDraftValue,
  validateVideoCameraMappingsJsonText,
  type ConfigTabValue,
  type VideoCameraMappingItem,
} from '@/sys/configGrouping'

const sys = useSysStore()
const auth = useAuthStore()
const canEdit = computed(() => auth.isSuperAdmin || auth.permCodes.has('sys:config:list:edit'))

const scopeMode = ref<'GLOBAL' | 'PROJECT' | 'REGION_SYSTEM'>('GLOBAL')
const selectedProject = ref('')
const selectedRegion = ref('')
const selectedSubsystem = ref('')
const projects = ref<Array<{ projectId: string; projectName: string; status: string; regions: Array<{ regionId: string; regionName: string; status: string }> }>>([])
const activeItems = ref<SysConfigItem[]>([])
const loading = ref(false)
const draft = reactive<Record<string, string>>({})
const savingGroup = ref('')
const seeding = ref(false)

// ---------------- AI 运行时加密密钥配置状态 ----------------
const aiLoading = ref(false)
const aiSaving = ref(false)
const aiTesting = ref(false)
const aiView = ref<Awaited<ReturnType<typeof sysApi.getAiRuntimeConfig>> | null>(null)
const aiTestResult = ref<{ reachable: boolean; httpStatus: number; latencyMs: number; testedUrl: string; message: string } | null>(null)
const aiForm = reactive({
  enabled: true,
  provider: 'openai-compatible',
  baseUrl: '',
  model: '',
  temperature: 0.2,
  maxTokens: 1000,
  timeoutSeconds: 55,
  systemPrompt: '',
  apiKey: '',
  clearApiKey: false,
})

const canEditAiSecret = computed(() => auth.isSuperAdmin && canEdit.value)

function aiScopeParams() {
  if (scopeMode.value === 'GLOBAL') return { scopeKind: 'GLOBAL' as const }
  if (scopeMode.value === 'PROJECT') {
    return {
      scopeKind: 'PROJECT' as const,
      projectId: selectedProject.value || undefined,
      subsystemCode: selectedSubsystem.value || undefined,
    }
  }
  return {
    scopeKind: 'REGION_SYSTEM' as const,
    projectId: selectedProject.value || undefined,
    regionId: selectedRegion.value || undefined,
    subsystemCode: selectedSubsystem.value || 'WMS',
  }
}

async function loadAiRuntimeConfig() {
  if (activeTab.value !== 'AI') return
  const params = aiScopeParams()
  if (params.scopeKind === 'PROJECT' && !params.projectId) {
    aiView.value = null
    return
  }
  if (params.scopeKind === 'REGION_SYSTEM' && (!params.projectId || !params.regionId || !params.subsystemCode)) {
    aiView.value = null
    return
  }
  aiLoading.value = true
  aiTestResult.value = null
  try {
    const data = await sysApi.getAiRuntimeConfig(params)
    aiView.value = data
    aiForm.enabled = data.enabled ?? true
    aiForm.provider = data.provider || 'openai-compatible'
    aiForm.baseUrl = data.baseUrl || ''
    aiForm.model = data.model || ''
    aiForm.temperature = data.temperature ?? 0.2
    aiForm.maxTokens = data.maxTokens ?? 1000
    aiForm.timeoutSeconds = data.timeoutSeconds ?? 55
    aiForm.systemPrompt = data.systemPrompt || ''
    aiForm.apiKey = ''
    aiForm.clearApiKey = false
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '加载 AI 密钥配置失败')
  } finally {
    aiLoading.value = false
  }
}

async function saveAiRuntimeConfig() {
  if (aiSaving.value || !canEditAiSecret.value) return
  const params = aiScopeParams()
  if (params.scopeKind !== 'GLOBAL' && !params.projectId) {
    ElMessage.warning('请先选择目标项目')
    return
  }
  if (params.scopeKind === 'REGION_SYSTEM' && (!params.regionId || !params.subsystemCode)) {
    ElMessage.warning('请先选择目标区域与子系统')
    return
  }
  aiSaving.value = true
  try {
    await sysApi.saveAiRuntimeConfig({
      ...params,
      enabled: aiForm.enabled,
      provider: aiForm.provider,
      baseUrl: aiForm.baseUrl.trim(),
      model: aiForm.model.trim(),
      temperature: Number(aiForm.temperature),
      maxTokens: Number(aiForm.maxTokens),
      timeoutSeconds: Number(aiForm.timeoutSeconds),
      systemPrompt: aiForm.systemPrompt,
      ...(aiForm.clearApiKey ? { clearApiKey: true } : (aiForm.apiKey.trim() ? { apiKey: aiForm.apiKey.trim() } : {})),
    })
    aiForm.apiKey = ''
    aiForm.clearApiKey = false
    ElMessage.success('AI 密钥与模型配置已加密保存，各子系统将在 15 秒内热同步生效')
    await loadAiRuntimeConfig()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '保存 AI 密钥配置失败')
  } finally {
    aiSaving.value = false
  }
}

async function testAiConnectivity() {
  if (aiTesting.value || !canEditAiSecret.value) return
  aiTesting.value = true
  aiTestResult.value = null
  try {
    const params = aiScopeParams()
    aiTestResult.value = await sysApi.testAiRuntimeConfig({
      ...params,
      baseUrl: aiForm.baseUrl.trim() || undefined,
      model: aiForm.model.trim() || undefined,
      apiKey: aiForm.apiKey.trim() || undefined,
      timeoutSeconds: 8,
    })
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '连通性测试请求失败')
  } finally {
    aiTesting.value = false
  }
}

async function revertAiOverride() {
  if (!canEditAiSecret.value || scopeMode.value === 'GLOBAL') return
  const params = aiScopeParams()
  try {
    await ElMessageBox.confirm('确认撤销当前作用域的 AI 密钥/模型覆盖，恢复继承上层配置？', '撤销 AI 分层覆盖', { type: 'warning' })
    await sysApi.deleteAiRuntimeOverride(params)
    ElMessage.success('已撤销当前作用域 AI 覆盖，并推送新版本号')
    await loadAiRuntimeConfig()
  } catch (e) {
    if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '撤销失败')
  }
}

// 当前选中的业务参数分类 Tab（默认展示 WMS 仓储，也可切 ALL 全部参数）
const activeTab = ref<ConfigTabValue>('WMS')
const keywordFilter = ref('')

const createDialog = ref(false)
const creating = ref(false)
const createForm = reactive({
  key: '',
  label: '',
  group: '业务参数',
  type: 'string' as ConfigType,
  value: '',
  optionsText: '',
  unit: '',
  remark: '',
})

const currentProjectRegions = computed(() =>
  projects.value.find((p) => p.projectId === selectedProject.value)?.regions || [],
)

const TAB_SUBSYSTEM_CODE: Partial<Record<ConfigTabValue, string>> = {
  WMS: 'WMS', SCS: 'SCS', PSMS: 'PSMS', EHMS: 'EHMS', DTS: 'DTS',
}

const currentTabDef = computed(() => CONFIG_TABS.find((t) => t.value === activeTab.value) || CONFIG_TABS[0])

function tabBadgeCount(tab: ConfigTabValue): number {
  return filterConfigsForTab(activeItems.value, tab).length
}

function dKey(c: SysConfigItem): string {
  return `${c.scopeKind || 'GLOBAL'}:${c.id}:${c.subsystemCode || ''}`
}

const filteredGroups = computed(() => {
  let pool = filterConfigsForTab(activeItems.value, activeTab.value)
  const kw = keywordFilter.value.trim().toLowerCase()
  if (kw) {
    pool = pool.filter((c) =>
      c.label.toLowerCase().includes(kw) || c.key.toLowerCase().includes(kw) || (c.remark || '').toLowerCase().includes(kw))
  }
  // ALL 视图下把平台基础组排在最后，业务参数靠前展示
  const groupOrder = new Map<string, number>()
  pool.forEach((c) => {
    if (!groupOrder.has(c.group)) groupOrder.set(c.group, groupOrder.size)
  })
  const names = [...groupOrder.keys()]
  return names.map((name) => ({ name, items: pool.filter((c) => c.group === name) }))
})

const globalExistingKeys = computed(() => {
  const keys = new Set<string>()
  for (const c of activeItems.value) {
    if ((c.scopeKind || 'GLOBAL') === 'GLOBAL') keys.add(c.key)
  }
  return keys
})

const missingPresetsCount = computed(() => {
  if (scopeMode.value !== 'GLOBAL') return 0
  return missingPresetsForTab(globalExistingKeys.value, activeTab.value).length
})

function syncDraft(items: SysConfigItem[]) {
  for (const k of Object.keys(draft)) delete draft[k]
  for (const c of items) draft[dKey(c)] = c.value
}

function scopeSubForWrite(rowSub?: string): string | undefined {
  if (rowSub) return rowSub
  if (scopeMode.value === 'PROJECT' || scopeMode.value === 'REGION_SYSTEM') {
    const tabSub = TAB_SUBSYSTEM_CODE[activeTab.value]
    if (tabSub) return tabSub
  }
  return scopeMode.value === 'REGION_SYSTEM' ? (selectedSubsystem.value || undefined) : undefined
}

async function loadProjects() {
  try {
    projects.value = await sysApi.listProjectsDirectory()
  } catch {
    projects.value = []
  }
}

async function loadConfigs() {
  loading.value = true
  try {
    if (scopeMode.value === 'GLOBAL') {
      const list = await sysApi.listConfigs()
      activeItems.value = list
      sys.configs = list
    } else if (scopeMode.value === 'PROJECT') {
      if (!selectedProject.value) {
        activeItems.value = []
        syncDraft([])
        return
      }
      // PROJECT 级按子系统隔离：传当前 Tab 对应子系统编码时只合入该子系统覆盖行
      const tabSub = TAB_SUBSYSTEM_CODE[activeTab.value] || (selectedSubsystem.value || undefined)
      const res = await sysApi.effectiveConfigs({ projectId: selectedProject.value, subsystemCode: tabSub })
      activeItems.value = res.items || []
    } else {
      if (!selectedProject.value || !selectedRegion.value) {
        activeItems.value = []
        syncDraft([])
        return
      }
      // REGION_SYSTEM 覆盖行在 scopeKind='REGION_SYSTEM' 时强制要求 subsystemCode
      const tabSub = TAB_SUBSYSTEM_CODE[activeTab.value]
      const subCode = selectedSubsystem.value || tabSub || 'WMS'
      if (!selectedSubsystem.value && !tabSub) selectedSubsystem.value = subCode
      const res = await sysApi.effectiveConfigs({
        projectId: selectedProject.value,
        regionId: selectedRegion.value,
        subsystemCode: selectedSubsystem.value || subCode,
      })
      activeItems.value = res.items || []
    }
    syncDraft(activeItems.value)
    if (activeTab.value === 'AI') {
      void loadAiRuntimeConfig()
    }
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '系统配置加载失败')
  } finally {
    loading.value = false
  }
}

function onScopeModeChange() {
  if (scopeMode.value === 'REGION_SYSTEM' && !selectedSubsystem.value) {
    selectedSubsystem.value = TAB_SUBSYSTEM_CODE[activeTab.value] || 'WMS'
  }
  void loadConfigs()
}

function onTabChange() {
  if (scopeMode.value !== 'GLOBAL') void loadConfigs()
  if (activeTab.value === 'AI') void loadAiRuntimeConfig()
}

onMounted(async () => {
  await Promise.all([loadProjects(), loadConfigs()])
})

function numVal(c: SysConfigItem) {
  return Number(draft[dKey(c)] ?? c.value)
}
function setNum(c: SysConfigItem, v: number | undefined) {
  draft[dKey(c)] = String(v ?? 0)
}
function boolVal(c: SysConfigItem) {
  return (draft[dKey(c)] ?? c.value) === 'true'
}
function setBool(c: SysConfigItem, v: boolean | string | number) {
  draft[dKey(c)] = String(Boolean(v))
}

function groupDirty(items: SysConfigItem[]) {
  return items.some((c) => (draft[dKey(c)] ?? c.value) !== c.value)
}

async function saveGroup(groupName: string, items: SysConfigItem[]) {
  if (savingGroup.value) return

  // 1. 先全部本地预校验通过再提交，杜绝循环调用中途失败造成的“半保存”
  const changed: Array<{ item: SysConfigItem; value: string }> = []
  for (const c of items) {
    const val = draft[dKey(c)] ?? c.value
    if (val === c.value) continue
    const err = validateConfigDraftValue(c, val)
    if (err) {
      ElMessage.warning(err)
      return
    }
    changed.push({ item: c, value: val })
  }
  if (changed.length === 0) {
    ElMessage.info('配置没有变化')
    return
  }

  savingGroup.value = groupName
  try {
    if (scopeMode.value === 'GLOBAL') {
      // 按各真实分组聚合提交（兼容 ALL 视图混合组保存）
      const byGroup = new Map<string, Array<{ key: string; value: string }>>()
      for (const { item, value } of changed) {
        const arr = byGroup.get(item.group) || []
        arr.push({ key: item.key, value })
        byGroup.set(item.group, arr)
      }
      let totalUpdated = 0
      for (const [gName, entries] of byGroup.entries()) {
        const res = await sysApi.saveConfigGroup(gName, entries)
        totalUpdated += res.updated || 0
      }
      if (totalUpdated === 0) ElMessage.info('配置没有变化')
      else ElMessage.success(`「${groupName}」已保存，更新 ${totalUpdated} 项参数`)
    } else {
      for (const { item, value } of changed) {
        if (item.scopeKind && item.scopeKind !== 'GLOBAL' && item.scopeKind !== 'LEGACY' && !item.inherited) {
          // 直接创建于当前 PROJECT / REGION_SYSTEM 层的专属行：按行 ID 原地更新，避免覆盖接口找 GLOBAL 基础行报 404
          await sysApi.updateConfigItemValue(item.id, value)
          continue
        }
        const p = item.projectId || selectedProject.value
        const r = item.regionId || selectedRegion.value
        const s = scopeSubForWrite(item.subsystemCode)
        await sysApi.upsertConfigOverride({
          key: item.key,
          value,
          scopeKind: scopeMode.value as 'PROJECT' | 'REGION_SYSTEM',
          projectId: p,
          ...(scopeMode.value === 'REGION_SYSTEM' ? { regionId: r, subsystemCode: s || selectedSubsystem.value } : {}),
          ...(scopeMode.value === 'PROJECT' && s ? { subsystemCode: s } : {}),
        })
      }
      ElMessage.success(`已为当前作用域保存 ${changed.length} 项覆盖配置`)
    }
    await loadConfigs()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败')
    await loadConfigs()
  } finally {
    savingGroup.value = ''
  }
}

async function seedPresetsForCurrentTab() {
  if (seeding.value || scopeMode.value !== 'GLOBAL') return
  const missing = missingPresetsForTab(globalExistingKeys.value, activeTab.value)
  if (missing.length === 0) {
    ElMessage.info('当前分类的标准参数模板已全部就位')
    return
  }
  try {
    await ElMessageBox.confirm(
      `即将为「${currentTabDef.value.label}」补齐 ${missing.length} 项标准参数（仅新增缺失项，绝不覆盖已有参数值）。确认执行？`,
      '补全标准参数模板',
      { type: 'info', confirmButtonText: '确认补齐', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  seeding.value = true
  let okCount = 0
  try {
    for (const t of missing) {
      await sysApi.createConfig({
        key: t.key,
        label: t.label,
        group: t.group,
        type: t.type,
        value: t.value,
        options: t.options,
        unit: t.unit,
        remark: t.remark,
        scopeKind: 'GLOBAL',
      })
      okCount++
    }
    ElMessage.success(`已成功补齐 ${okCount} 项标准参数`)
    await loadConfigs()
  } catch (e) {
    ElMessage.error(`补齐过程中断（已完成 ${okCount} 项）：${e instanceof Error ? e.message : '创建失败'}`)
    await loadConfigs()
  } finally {
    seeding.value = false
  }
}

function openCreate(presetKeyPrefix?: string) {
  const tabSub = TAB_SUBSYSTEM_CODE[activeTab.value]
  let defaultGroup = '业务参数'
  if (activeTab.value !== 'ALL' && activeTab.value !== 'PLATFORM') {
    defaultGroup = currentTabDef.value.label
    if (activeTab.value === 'VIDEO') defaultGroup = '视频监控参数(VIDEO)'
    if (activeTab.value === 'AI') defaultGroup = '大模型参数(AI)'
  }
  Object.assign(createForm, {
    key: presetKeyPrefix || '',
    label: '',
    group: defaultGroup,
    type: 'string' as ConfigType,
    value: '',
    optionsText: '',
    unit: '',
    remark: '',
  })
  if (tabSub && scopeMode.value === 'REGION_SYSTEM' && !selectedSubsystem.value) {
    selectedSubsystem.value = tabSub
  }
  createDialog.value = true
}

async function submitCreate() {
  const k = createForm.key.trim()
  if (/password|passwd/i.test(k) || /(?:apiKey|apikey)$/i.test(k)) {
    ElMessage.error('安全规范禁止明文密码或 API 密钥本体入参表，请改用密钥引用键（如 ai.llm.apiKeyRef）')
    return
  }
  const options = createForm.type === 'select'
    ? createForm.optionsText.split(/[,，\n]/).map((s) => s.trim()).filter(Boolean)
    : undefined
  const val = createForm.value.trim()
  const err = validateConfigDraftValue({ type: createForm.type, options, label: createForm.label, key: k } as SysConfigItem, val)
  if (err) {
    ElMessage.warning(err)
    return
  }

  creating.value = true
  try {
    const subForWrite = scopeMode.value === 'REGION_SYSTEM'
      ? (selectedSubsystem.value || undefined)
      : (scopeMode.value === 'PROJECT' ? TAB_SUBSYSTEM_CODE[activeTab.value] : undefined)

    await sysApi.createConfig({
      key: k,
      label: createForm.label.trim(),
      group: createForm.group.trim(),
      type: createForm.type,
      value: val,
      options,
      unit: createForm.unit.trim() || undefined,
      remark: createForm.remark.trim() || undefined,
      scopeKind: scopeMode.value,
      ...(scopeMode.value !== 'GLOBAL' ? { projectId: selectedProject.value } : {}),
      ...(scopeMode.value === 'REGION_SYSTEM' ? { regionId: selectedRegion.value } : {}),
      ...(subForWrite ? { subsystemCode: subForWrite } : {}),
    })
    ElMessage.success('动态配置项已创建')
    createDialog.value = false
    await loadConfigs()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '新增失败')
  } finally {
    creating.value = false
  }
}

function removeOrRevert(c: SysConfigItem) {
  const isOverride = scopeMode.value !== 'GLOBAL' && !c.inherited && c.scopeKind !== 'GLOBAL'
  const rowSub = c.subsystemCode || ''
  return ElMessageBox.confirm(
    isOverride
      ? `确认移除「${c.label}」在当前作用域的覆盖值，并恢复继承全局默认？`
      : `确认删除自定义配置项「${c.label}」(${c.key})？`,
    isOverride ? '恢复继承' : '删除配置项',
    { type: 'warning' },
  )
    .then(async () => {
      void rowSub
      await sysApi.deleteConfig(c.id)
      ElMessage.success(isOverride ? '已恢复继承全局配置' : '配置项已删除')
      await loadConfigs()
    })
    .catch((e) => {
      if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '操作失败')
    })
}

function canRemoveRow(c: SysConfigItem): boolean {
  if (!canEdit.value) return false
  if (scopeMode.value !== 'GLOBAL') return !c.inherited && (c.scopeKind || '') !== 'GLOBAL'
  // 与后端 ConfigService.deleteConfig 保护口径保持一致：仅保护内置核心全局配置，允许删除用户新增的自定义全局参数
  const isProtectedCoreKey = ['sys.name', 'sys.version', 'sys.footer'].includes(c.key)
    || c.key.startsWith('security.') || c.key.startsWith('session.') || c.key.startsWith('monitor.')
  if (isProtectedCoreKey) return false
  return !c.id.startsWith('cfg-biz-')
}

const videoMappingsPreviewOpen = ref(false)

function getVideoTotalCountDraft(items: SysConfigItem[]): number {
  const totalItem = items.find((x) => x.key === 'video.camera.totalCount')
    || activeItems.value.find((x) => x.key === 'video.camera.totalCount')
  if (!totalItem) return 8
  const raw = Number(draft[dKey(totalItem)] ?? totalItem.value)
  return Number.isFinite(raw) ? Math.max(1, Math.min(64, Math.floor(raw))) : 8
}

function videoMappingsValidation(c: SysConfigItem): { ok: boolean; items: VideoCameraMappingItem[]; error?: string } {
  return validateVideoCameraMappingsJsonText(draft[dKey(c)] ?? c.value)
}

function autoFillVideoMappings(c: SysConfigItem, items: SysConfigItem[]) {
  const target = getVideoTotalCountDraft(items)
  draft[dKey(c)] = syncCameraMappingsToTotalCount(draft[dKey(c)] ?? c.value, target)
  ElMessage.success(`已按总数 ${target} 路自动补齐摄像头中英文点位映射，请点击「保存」生效`)
}

function formatVideoMappingsJson(c: SysConfigItem) {
  const res = videoMappingsValidation(c)
  if (!res.ok) {
    ElMessage.warning(res.error || 'JSON 语法校验未通过')
    return
  }
  try {
    draft[dKey(c)] = JSON.stringify(JSON.parse(draft[dKey(c)] ?? c.value), null, 2)
    ElMessage.success(`JSON 校验通过并已格式化（共 ${res.items.length} 路机位）`)
  } catch {
    ElMessage.warning('JSON 格式化失败')
  }
}

function selectPlaceholder(): string {
  return scopeMode.value !== 'GLOBAL' && !selectedProject.value ? '请先选择项目' : ''
}
</script>

<template>
  <div class="config-page">
    <el-card shadow="never" class="intro-banner">
      <div class="intro-title">五大业务系统统一参数配置中心</div>
      <div class="intro-desc">
        面向 <b>PSMS 工艺 / WMS 仓储 / EHMS 设备健康 / SCS 安全 / DTS 数字孪生</b> 提供统一的参数配置界面与动态拉取接口；现场业务调整只改配置、不改程序源码。
        <span>各业务系统由<b>后端服务</b>通过 <code>/api/v1/sys/configs/business-params?subsystemCode=...</code> 携带服务令牌动态拉取（不暴露平台安全策略）。</span>
      </div>
    </el-card>

    <el-card shadow="never" class="scope-toolbar">
      <div class="toolbar-row">
        <div class="toolbar-left">
          <span class="scope-title">配置生效作用域：</span>
          <el-radio-group v-model="scopeMode" size="small" @change="onScopeModeChange">
            <el-radio-button value="GLOBAL">全局默认 (GLOBAL)</el-radio-button>
            <el-radio-button value="PROJECT">项目级覆盖 (PROJECT)</el-radio-button>
            <el-radio-button value="REGION_SYSTEM">区域子系统覆盖</el-radio-button>
          </el-radio-group>
          <el-select
            v-if="scopeMode !== 'GLOBAL'"
            v-model="selectedProject"
            filterable
            placeholder="选择目标项目"
            size="small"
            style="width:230px"
            @change="selectedRegion = ''; loadConfigs()"
          >
            <el-option v-for="p in projects" :key="p.projectId" :label="`${p.projectName} (${p.projectId})`" :value="p.projectId" />
          </el-select>
          <el-select
            v-if="scopeMode === 'REGION_SYSTEM'"
            v-model="selectedRegion"
            filterable
            placeholder="选择目标区域"
            size="small"
            style="width:180px"
            @change="loadConfigs"
          >
            <el-option v-for="r in currentProjectRegions" :key="r.regionId" :label="`${r.regionName} (${r.regionId})`" :value="r.regionId" />
          </el-select>
          <el-select
            v-if="scopeMode === 'REGION_SYSTEM' || (scopeMode === 'PROJECT' && (activeTab === 'ALL' || activeTab === 'PLATFORM' || activeTab === 'AI'))"
            v-model="selectedSubsystem"
            placeholder="子系统(可选)"
            size="small"
            style="width:130px"
            clearable
            @change="loadConfigs"
          >
            <el-option v-for="s in ['PSMS', 'WMS', 'EHMS', 'SCS', 'DTS']" :key="s" :label="s" :value="s" />
          </el-select>
        </div>
        <div class="toolbar-right">
          <el-input
            v-model="keywordFilter"
            size="small"
            clearable
            placeholder="搜索参数名称 / 键"
            style="width:200px"
          />
          <el-button size="small" :loading="loading" @click="loadConfigs">刷新</el-button>
          <el-button
            v-if="canEdit && scopeMode === 'GLOBAL'"
            size="small"
            type="success"
            plain
            :loading="seeding"
            :disabled="missingPresetsCount === 0"
            @click="seedPresetsForCurrentTab"
          >补全本类标准参数 ({{ missingPresetsCount }})</el-button>
          <el-button v-if="canEdit" size="small" type="primary" @click="openCreate()">新增参数</el-button>
        </div>
      </div>

      <el-tabs v-model="activeTab" class="system-tabs" @tab-change="onTabChange">
        <el-tab-pane v-for="t in CONFIG_TABS" :key="t.value" :name="t.value">
          <template #label>
            <span class="tab-label">
              {{ t.label }}
              <el-badge
                v-if="tabBadgeCount(t.value) > 0"
                :value="tabBadgeCount(t.value)"
                type="primary"
                class="tab-badge"
              />
            </span>
          </template>
        </el-tab-pane>
      </el-tabs>

      <div class="scope-hint">
        当前分类：<b>{{ currentTabDef.label }}</b> · {{ currentTabDef.hint }}。分层继承：<code>REGION_SYSTEM &gt; PROJECT &gt; GLOBAL</code>（项目级覆盖支持按子系统隔离互不串台）。
      </div>
    </el-card>

    <el-alert
      v-if="!canEdit"
      title="当前账号为只读权限，可查看配置但不能修改；如需调整请联系管理员在 IAM 授予编辑权限。"
      type="info"
      :closable="false"
      show-icon
    />
    <el-alert
      v-else-if="selectPlaceholder()"
      :title="selectPlaceholder()"
      type="warning"
      :closable="false"
      show-icon
    />

    <el-card v-if="activeTab === 'AI'" v-loading="aiLoading" shadow="never" class="ai-cred-card">
      <template #header>
        <div class="group-header">
          <span class="panel-title">
            AI 运行时密钥与模型安全托管（AES-256-GCM 加密）
            <el-tag v-if="aiView" size="small" :type="aiView.apiKeyConfigured ? 'success' : 'warning'" style="margin-left:8px">
              {{ aiView.apiKeyConfigured ? `密钥已配置：${aiView.apiKeyMasked}` : '尚未配置密钥' }}
            </el-tag>
            <el-tag v-if="aiView" size="small" type="info" style="margin-left:6px">
              版本 v{{ aiView.version }}
            </el-tag>
            <el-tag v-if="scopeMode !== 'GLOBAL' && aiView" size="small" :type="aiView.hasOverride ? 'warning' : 'info'" style="margin-left:6px">
              {{ aiView.hasOverride ? '当前作用域已覆盖' : '继承上层配置' }}
            </el-tag>
          </span>
          <div style="display:flex;gap:8px;align-items:center">
            <el-button
              v-if="canEditAiSecret && scopeMode !== 'GLOBAL' && aiView?.hasOverride"
              size="small"
              type="danger"
              plain
              @click="revertAiOverride"
            >撤销覆盖</el-button>
            <el-button
              v-if="canEditAiSecret"
              size="small"
              :loading="aiTesting"
              @click="testAiConnectivity"
            >测试连通性</el-button>
            <el-button
              v-if="canEditAiSecret"
              size="small"
              type="primary"
              :loading="aiSaving"
              @click="saveAiRuntimeConfig"
            >{{ scopeMode === 'GLOBAL' ? '保存全局 AI 密钥配置' : '保存当前作用域 AI 覆盖' }}</el-button>
          </div>
        </div>
      </template>

      <el-alert
        type="success"
        :closable="false"
        show-icon
        style="margin-bottom:14px"
        title="独立加密表 sys.sys_ai_credential 托管 · 管理页永不回显明文 · 审计与哈希链仅记脱敏尾号和版本号 · 仅限集群内网 X-SSO-Service-Token 调 /api/v1/sys/internal/ai-runtime 热同步（公网/HAProxy 已阻断）"
      />
      <el-alert
        v-if="aiView && !aiView.masterKeyReady"
        type="error"
        :closable="false"
        show-icon
        style="margin-bottom:14px"
        title="检测到后端尚未配置 SYS_AI_MASTER_KEY 主密钥，请先在 K8s Secret/sys-runtime 注入 32 字节主密钥后再写入 API Key。"
      />
      <el-alert
        v-if="aiTestResult"
        :type="aiTestResult.reachable ? 'success' : 'error'"
        show-icon
        style="margin-bottom:14px"
        :title="`${aiTestResult.message}（HTTP ${aiTestResult.httpStatus} · ${aiTestResult.latencyMs}ms · ${aiTestResult.testedUrl}）`"
        @close="aiTestResult = null"
      />

      <el-form v-if="aiView" label-width="180px" class="config-form">
        <el-form-item label="启用 AI 运行时">
          <el-switch v-model="aiForm.enabled" :disabled="!canEditAiSecret" active-text="启用" inactive-text="停用" />
        </el-form-item>
        <el-form-item label="模型服务提供方">
          <el-select v-model="aiForm.provider" :disabled="!canEditAiSecret" style="width:280px">
            <el-option value="openai-compatible" label="OpenAI 兼容接口（推荐 / 本地代理）" />
            <el-option value="dashscope" label="阿里云百炼 DashScope" />
            <el-option value="deepseek" label="DeepSeek" />
            <el-option value="vllm" label="本地 vLLM / Qwen 推理机" />
            <el-option value="custom" label="自定义 OpenAI 协议端点" />
          </el-select>
        </el-form-item>
        <el-form-item label="模型接口地址 (baseUrl)">
          <el-input
            v-model="aiForm.baseUrl"
            :disabled="!canEditAiSecret"
            style="max-width:560px"
            placeholder="例如：http://wms-agent-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1"
          />
        </el-form-item>
        <el-form-item label="模型名称 (model)">
          <el-input
            v-model="aiForm.model"
            :disabled="!canEditAiSecret"
            style="max-width:360px"
            placeholder="例如：Qwen3.8-27B"
          />
        </el-form-item>
        <el-form-item label="API 密钥 (AES-256-GCM)">
          <div style="display:flex;align-items:center;gap:12px;flex-wrap:wrap;width:100%">
            <el-input
              v-model="aiForm.apiKey"
              type="password"
              show-password
              autocomplete="new-password"
              :disabled="!canEditAiSecret || aiForm.clearApiKey"
              style="max-width:420px"
              :placeholder="aiView.apiKeyConfigured ? `已加密保存（${aiView.apiKeyMasked}），留空则保持原密钥不变` : '输入新 API Key（如 sk-...），保存后自动 AES-256-GCM 加密'"
            />
            <el-checkbox v-if="canEditAiSecret && aiView.apiKeyConfigured" v-model="aiForm.clearApiKey">
              清空当前层密钥
            </el-checkbox>
          </div>
          <div class="cfg-remark">
            安全规则：留空提交不改动既有密文；填写新密钥会自动生成全新随机 IV 并推进 <code>version</code>，子系统 15 秒轮询自动热更新。
          </div>
        </el-form-item>
        <el-form-item label="推理参数">
          <div style="display:flex;gap:16px;flex-wrap:wrap;align-items:center">
            <span>温度：<el-input-number v-model="aiForm.temperature" :min="0" :max="2" :step="0.1" :precision="2" :disabled="!canEditAiSecret" size="small" /></span>
            <span>最大 Token：<el-input-number v-model="aiForm.maxTokens" :min="64" :max="131072" :step="100" :disabled="!canEditAiSecret" size="small" /></span>
            <span>超时(秒)：<el-input-number v-model="aiForm.timeoutSeconds" :min="3" :max="300" :step="5" :disabled="!canEditAiSecret" size="small" /></span>
          </div>
        </el-form-item>
        <el-form-item label="统一系统提示词（可选）">
          <el-input
            v-model="aiForm.systemPrompt"
            type="textarea"
            :rows="3"
            :disabled="!canEditAiSecret"
            style="max-width:640px"
            placeholder="留空则自动回退读取下方公共参数 ai.llm.systemPrompt"
          />
        </el-form-item>
        <el-form-item v-if="aiView.updatedAt" label="最近更新">
          <span class="cfg-remark" style="margin-top:0">
            版本 <code>v{{ aiView.version }}</code> · 操作人：{{ aiView.updatedBy || 'system' }} · 时间：{{ aiView.updatedAt }}
          </span>
        </el-form-item>
      </el-form>
    </el-card>

    <el-empty
      v-if="!loading && filteredGroups.length === 0"
      :description="`当前分类（${currentTabDef.label}）暂无参数，可点击右上角「补全本类标准参数」或「新增参数」`"
    />

    <el-card v-for="g in filteredGroups" :key="g.name" shadow="never" class="group-card">
      <template #header>
        <div class="group-header">
          <span class="panel-title">{{ g.name }} <small class="group-count">（{{ g.items.length }} 项）</small></span>
          <el-button
            v-if="canEdit"
            type="primary"
            size="small"
            :loading="savingGroup === g.name"
            :disabled="!groupDirty(g.items) || savingGroup !== ''"
            @click="saveGroup(g.name, g.items)"
          >{{ scopeMode === 'GLOBAL' ? '保存本组' : '保存当前作用域覆盖' }}</el-button>
        </div>
      </template>

      <el-form label-width="220px" class="config-form">
        <el-form-item v-for="c in g.items" :key="dKey(c)">
          <template #label>
            <span class="cfg-label">
              {{ c.label }}
              <el-tag v-if="scopeMode !== 'GLOBAL'" size="small" :type="c.inherited ? 'info' : 'warning'" style="margin-left:4px">
                {{ c.inherited ? '继承全局' : '已覆盖' }}
              </el-tag>
            </span>
          </template>

          <template v-if="c.type === 'string'">
            <el-input
              v-if="isLongTextConfig(c)"
              :model-value="draft[dKey(c)]"
              type="textarea"
              :rows="4"
              :disabled="!canEdit"
              style="max-width:640px"
              placeholder="支持多行提示词模板（≤4000 字）"
              @update:model-value="(v: string) => { draft[dKey(c)] = v }"
            />
            <el-input
              v-else
              v-model="draft[dKey(c)]"
              :disabled="!canEdit"
              style="max-width:360px"
            />
          </template>

          <div v-else-if="c.type === 'textarea' && isVideoMappingsJsonKey(c.key)" class="video-json-editor">
            <div class="video-json-toolbar">
              <el-tag size="small" :type="videoMappingsValidation(c).ok ? 'success' : 'danger'">
                {{ videoMappingsValidation(c).ok ? `JSON 合法 · 已配置 ${videoMappingsValidation(c).items.length} 路机位` : `校验未通过：${videoMappingsValidation(c).error}` }}
              </el-tag>
              <span class="video-json-len">{{ (draft[dKey(c)] ?? '').length }} / 32000 字符</span>
              <el-button v-if="canEdit" size="small" type="primary" plain @click="autoFillVideoMappings(c, g.items)">
                按总数({{ getVideoTotalCountDraft(g.items) }}路)补齐机位
              </el-button>
              <el-button v-if="canEdit" size="small" plain @click="formatVideoMappingsJson(c)">校验并格式化</el-button>
              <el-button size="small" link type="primary" @click="videoMappingsPreviewOpen = !videoMappingsPreviewOpen">
                {{ videoMappingsPreviewOpen ? '收起机位预览' : '预览机位清单' }}
              </el-button>
            </div>
            <el-input
              :model-value="draft[dKey(c)]"
              type="textarea"
              :rows="8"
              :disabled="!canEdit"
              style="max-width:760px;font-family:Consolas,monospace"
              placeholder="JSON 数组，每项含 cameraCode/nameZh/nameEn/areaCode/deviceCodes/enabled（≤32000字，禁裸 rtsp://）"
              @update:model-value="(v: string) => { draft[dKey(c)] = v }"
            />
            <el-table
              v-if="videoMappingsPreviewOpen && videoMappingsValidation(c).ok"
              :data="videoMappingsValidation(c).items"
              size="small"
              border
              max-height="260"
              style="margin-top:8px;max-width:760px"
            >
              <el-table-column prop="cameraCode" label="机位编码" width="100" />
              <el-table-column prop="nameZh" label="中文名称" min-width="160" />
              <el-table-column prop="nameEn" label="英文名称" min-width="160" />
              <el-table-column prop="areaCode" label="区域" width="130" />
              <el-table-column label="关联设备" min-width="120">
                <template #default="{ row }">{{ (row.deviceCodes || []).join(', ') || '—' }}</template>
              </el-table-column>
              <el-table-column label="CAD 标定" width="90" align="center">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.cadX != null ? 'success' : 'warning'">
                    {{ row.cadX != null ? '已标定' : '待标定' }}
                  </el-tag>
                </template>
              </el-table-column>
            </el-table>
          </div>

          <el-input
            v-else-if="c.type === 'textarea'"
            :model-value="draft[dKey(c)]"
            type="textarea"
            :rows="4"
            :disabled="!canEdit"
            style="max-width:640px"
            placeholder="请输入长文本/提示词模板（≤4000 字）"
            @update:model-value="(v: string) => { draft[dKey(c)] = v }"
          />

          <el-input-number
            v-else-if="c.type === 'number'"
            :model-value="numVal(c)"
            :min="numberBoundsForConfig(c).min"
            :max="numberBoundsForConfig(c).max"
            :precision="numberBoundsForConfig(c).precision"
            :step="numberBoundsForConfig(c).step"
            :disabled="!canEdit"
            @update:model-value="(v: number | undefined) => setNum(c, v)"
          />

          <el-switch
            v-else-if="c.type === 'boolean'"
            :model-value="boolVal(c)"
            :disabled="!canEdit"
            active-text="开启"
            inactive-text="关闭"
            @update:model-value="(v: boolean | string | number) => setBool(c, v)"
          />

          <el-select v-else-if="c.type === 'select'" :model-value="draft[dKey(c)]" :disabled="!canEdit" style="min-width:240px" @update:model-value="(v: string) => { draft[dKey(c)] = v }">
            <el-option v-for="o in c.options || []" :key="o" :label="o" :value="o" />
          </el-select>

          <span v-if="c.unit" class="cfg-unit">{{ c.unit }}</span>
          <el-button
            v-if="canRemoveRow(c)"
            link
            type="danger"
            size="small"
            style="margin-left:12px"
            @click="removeOrRevert(c)"
          >{{ scopeMode !== 'GLOBAL' ? '恢复继承' : '删除' }}</el-button>

          <div class="cfg-remark">
            {{ c.remark ? c.remark + ' · ' : '' }}参数键：<code>{{ c.key }}</code>
            <span v-if="c.subsystemCode"> · 归属子系统：{{ c.subsystemCode }}</span>
            <span v-else-if="c.scopeKind"> · 来源层：{{ c.scopeKind }}</span>
          </div>
        </el-form-item>
      </el-form>
    </el-card>

    <el-dialog v-model="createDialog" title="新增动态系统配置项" width="min(620px, 95vw)">
      <el-form label-width="110px">
        <el-form-item label="目标作用域">
          <el-tag>{{ scopeMode }}{{ selectedProject ? ' / ' + selectedProject : '' }}{{ selectedRegion ? ' / ' + selectedRegion : '' }}{{ selectedSubsystem ? ' / ' + selectedSubsystem : '' }}</el-tag>
          <span v-if="scopeMode !== 'GLOBAL'" style="margin-left:8px;font-size:12px;color:#909399">保存后归入当前分类「{{ currentTabDef.label }}」</span>
        </el-form-item>
        <el-form-item label="配置分组"><el-input v-model="createForm.group" placeholder="如：仓储参数(WMS) / 大模型参数(AI)" /></el-form-item>
        <el-form-item label="参数键"><el-input v-model="createForm.key" placeholder="按归属前缀命名，如 wms.xxx / scs.xxx / ai.llm.xxx" /></el-form-item>
        <el-form-item label="参数名称"><el-input v-model="createForm.label" placeholder="如：钢材跨数量" /></el-form-item>
        <el-form-item label="数据类型">
          <el-select v-model="createForm.type" style="width:100%">
            <el-option value="string" label="单行文本 (string，≤500字)" />
            <el-option value="textarea" label="多行长文本/提示词 (textarea，≤4000字)" />
            <el-option value="number" label="数值 (number)" />
            <el-option value="boolean" label="开关 (boolean: true/false)" />
            <el-option value="select" label="下拉枚举 (select)" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="createForm.type === 'select'" label="可选项">
          <el-input v-model="createForm.optionsText" placeholder="逗号分隔，如：INFO,WARNING,SERIOUS,CRITICAL" />
        </el-form-item>
        <el-form-item label="默认值">
          <el-input v-if="createForm.type === 'textarea'" v-model="createForm.value" type="textarea" :rows="4" />
          <el-input v-else v-model="createForm.value" />
        </el-form-item>
        <el-form-item label="单位/备注">
          <div style="display:flex;gap:8px;width:100%">
            <el-input v-model="createForm.unit" placeholder="单位（可选）" style="width:120px" />
            <el-input v-model="createForm.remark" placeholder="说明（可选）" />
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createDialog = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="submitCreate">确认创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped lang="scss">
.config-page { display: flex; flex-direction: column; gap: 14px; max-width: 1180px; }
.intro-banner { background: linear-gradient(135deg, #f0f6ff 0%, #f7fbff 100%); border: 1px solid #d6e6ff; }
.intro-title { font-size: 16px; font-weight: 700; color: #1d3b73; margin-bottom: 6px; }
.intro-desc { font-size: 12.5px; line-height: 1.7; color: #41536e; display: flex; flex-direction: column; gap: 2px; }
.intro-desc code { background: rgba(64, 158, 255, 0.1); padding: 1px 5px; border-radius: 3px; color: #245bb5; font-size: 12px; }
.toolbar-row { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; }
.toolbar-left, .toolbar-right { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.scope-title { font-size: 13px; font-weight: 600; color: var(--iam-text-strong); }
.system-tabs { margin-top: 10px; margin-bottom: -4px; }
.tab-label { display: inline-flex; align-items: center; gap: 6px; padding-right: 4px; }
.tab-badge :deep(.el-badge__content) { transform: translateY(-2px) scale(0.85); }
.scope-hint { margin-top: 6px; font-size: 12px; color: var(--iam-text-muted); line-height: 1.6; }
.ai-cred-card { border: 1px solid #c6e2ff; background: #fbfdff; }
.ai-cred-card .panel-title { font-size: 15px; font-weight: 600; color: #1d3b73; display: inline-flex; align-items: center; flex-wrap: wrap; }
.group-card .panel-title { font-size: 15px; font-weight: 600; color: var(--iam-text-strong); }
.group-count { font-size: 12px; font-weight: 400; color: var(--iam-text-muted); }
.group-header { display: flex; align-items: center; justify-content: space-between; }
.cfg-label { font-size: 13px; color: var(--iam-text-base); }
.cfg-unit { margin-left: 10px; font-size: 12px; color: var(--iam-text-muted); }
.cfg-remark { width: 100%; font-size: 11px; color: var(--iam-text-muted); margin-top: 4px; line-height: 1.5; }
.video-json-editor { display: flex; flex-direction: column; gap: 6px; width: 100%; }
.video-json-toolbar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.video-json-len { font-size: 11px; color: var(--iam-text-muted); }
</style>
