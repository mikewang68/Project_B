<script setup lang="ts">
import { reactive, ref, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { sysApi } from '@/api/sys'
import { useSysStore } from '@/stores/sys'
import { useAuthStore } from '@/stores/auth'
import type { ConfigType, SysConfigItem } from '@/sys/types'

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

// 新增动态配置项弹窗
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

const DEFAULT_GROUP_ORDER = ['基础设置', '安全策略', '会话设置', '运行监测']

const groups = computed(() => {
  const known = new Set(DEFAULT_GROUP_ORDER)
  const extraGroups = [...new Set(activeItems.value.map((c) => c.group).filter((g) => !known.has(g)))].sort()
  const order = [...DEFAULT_GROUP_ORDER, ...extraGroups]
  return order
    .map((g) => ({ name: g, items: activeItems.value.filter((c) => c.group === g) }))
    .filter((g) => g.items.length > 0)
})

function syncDraft(items: SysConfigItem[]) {
  for (const k of Object.keys(draft)) delete draft[k]
  for (const c of items) draft[c.key] = c.value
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
        return
      }
      const res = await sysApi.effectiveConfigs({ projectId: selectedProject.value })
      activeItems.value = res.items || []
    } else {
      if (!selectedProject.value || !selectedRegion.value || !selectedSubsystem.value) {
        activeItems.value = []
        return
      }
      const res = await sysApi.effectiveConfigs({
        projectId: selectedProject.value,
        regionId: selectedRegion.value,
        subsystemCode: selectedSubsystem.value,
      })
      activeItems.value = res.items || []
    }
    syncDraft(activeItems.value)
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '系统配置加载失败')
  } finally {
    loading.value = false
  }
}

onMounted(async () => {
  await Promise.all([loadProjects(), loadConfigs()])
})

function numVal(c: SysConfigItem) {
  return Number(draft[c.key] ?? c.value)
}
function setNum(c: SysConfigItem, v: number | undefined) {
  draft[c.key] = String(v ?? 0)
}
function boolVal(c: SysConfigItem) {
  return (draft[c.key] ?? c.value) === 'true'
}
function setBool(c: SysConfigItem, v: boolean | string | number) {
  draft[c.key] = String(Boolean(v))
}

function groupDirty(items: SysConfigItem[]) {
  return items.some((c) => draft[c.key] !== c.value)
}

async function saveGroup(groupName: string, items: SysConfigItem[]) {
  if (savingGroup.value) return
  savingGroup.value = groupName
  try {
    if (scopeMode.value === 'GLOBAL') {
      const entries = items.map((c) => ({ key: c.key, value: draft[c.key] ?? c.value }))
      const res = await sysApi.saveConfigGroup(groupName, entries)
      if (res.updated === 0) ElMessage.info('配置没有变化')
      else ElMessage.success(`「${groupName}」已保存，更新 ${res.updated} 项`)
    } else {
      const changed = items.filter((c) => (draft[c.key] ?? c.value) !== c.value)
      if (changed.length === 0) {
        ElMessage.info('配置没有变化')
        return
      }
      for (const c of changed) {
        await sysApi.upsertConfigOverride({
          key: c.key,
          value: draft[c.key] ?? c.value,
          scopeKind: scopeMode.value,
          projectId: selectedProject.value,
          ...(scopeMode.value === 'REGION_SYSTEM'
            ? { regionId: selectedRegion.value, subsystemCode: selectedSubsystem.value }
            : {}),
        })
      }
      ElMessage.success(`已为当前作用域保存 ${changed.length} 项覆盖配置`)
    }
    await loadConfigs()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败')
  } finally {
    savingGroup.value = ''
  }
}

function openCreate() {
  Object.assign(createForm, {
    key: '',
    label: '',
    group: '业务参数',
    type: 'string' as ConfigType,
    value: '',
    optionsText: '',
    unit: '',
    remark: '',
  })
  createDialog.value = true
}

async function submitCreate() {
  creating.value = true
  try {
    const options = createForm.type === 'select'
      ? createForm.optionsText.split(/[,，\n]/).map((s) => s.trim()).filter(Boolean)
      : undefined
    await sysApi.createConfig({
      key: createForm.key.trim(),
      label: createForm.label.trim(),
      group: createForm.group.trim(),
      type: createForm.type,
      value: createForm.value.trim(),
      options,
      unit: createForm.unit.trim() || undefined,
      remark: createForm.remark.trim() || undefined,
      scopeKind: scopeMode.value,
      ...(scopeMode.value !== 'GLOBAL' ? { projectId: selectedProject.value } : {}),
      ...(scopeMode.value === 'REGION_SYSTEM'
        ? { regionId: selectedRegion.value, subsystemCode: selectedSubsystem.value }
        : {}),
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

async function removeOrRevert(c: SysConfigItem) {
  const isOverride = scopeMode.value !== 'GLOBAL' && !c.inherited
  try {
    await ElMessageBox.confirm(
      isOverride
        ? `确认移除「${c.label}」在当前作用域的覆盖值，并恢复继承全局默认？`
        : `确认删除自定义配置项「${c.label}」(${c.key})？`,
      isOverride ? '恢复继承' : '删除配置项',
      { type: 'warning' },
    )
    await sysApi.deleteConfig(c.id)
    ElMessage.success(isOverride ? '已恢复继承全局配置' : '配置项已删除')
    await loadConfigs()
  } catch (e) {
    if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '操作失败')
  }
}
</script>

<template>
  <div class="config-page">
    <el-card shadow="never" class="scope-toolbar">
      <div class="toolbar-row">
        <div class="toolbar-left">
          <span class="scope-title">配置生效作用域：</span>
          <el-radio-group v-model="scopeMode" size="small" @change="loadConfigs">
            <el-radio-button value="GLOBAL">全局默认 (GLOBAL)</el-radio-button>
            <el-radio-button value="PROJECT">项目级覆盖 (PROJECT)</el-radio-button>
            <el-radio-button value="REGION_SYSTEM">区域子系统覆盖</el-radio-button>
          </el-radio-group>
          <el-select
            v-if="scopeMode !== 'GLOBAL'"
            v-model="selectedProject"
            filterable
            allow-create
            placeholder="选择或输入项目(如 PROJECT_C)"
            size="small"
            style="width:200px"
            @change="selectedRegion = ''; loadConfigs()"
          >
            <el-option v-for="p in projects" :key="p.projectId" :label="`${p.projectName} (${p.projectId})`" :value="p.projectId" />
          </el-select>
          <el-select
            v-if="scopeMode === 'REGION_SYSTEM'"
            v-model="selectedRegion"
            filterable
            allow-create
            placeholder="选择或输入区域"
            size="small"
            style="width:160px"
            @change="loadConfigs"
          >
            <el-option v-for="r in currentProjectRegions" :key="r.regionId" :label="`${r.regionName} (${r.regionId})`" :value="r.regionId" />
          </el-select>
          <el-select
            v-if="scopeMode === 'REGION_SYSTEM'"
            v-model="selectedSubsystem"
            filterable
            allow-create
            placeholder="子系统编码"
            size="small"
            style="width:125px"
            @change="loadConfigs"
          >
            <el-option v-for="s in ['PSMS', 'WMS', 'EHMS', 'SCS', 'DTS', 'TRUST', 'IAM', 'SYS']" :key="s" :label="s" :value="s" />
          </el-select>
        </div>
        <div class="toolbar-right">
          <el-button size="small" :loading="loading" @click="loadConfigs">刷新</el-button>
          <el-button v-if="canEdit" size="small" type="primary" @click="openCreate">新增动态配置</el-button>
        </div>
      </div>
      <div class="scope-hint">
        分层继承规则：<code>REGION_SYSTEM &gt; PROJECT &gt; GLOBAL</code>；全局安全策略与会话设置实时联动 IAM 认证与密码校验引擎。
      </div>
    </el-card>

    <el-alert
      v-if="!canEdit"
      title="当前账号为只读权限，可查看配置但不能修改；如需调整请联系管理员在 IAM 授予编辑权限。"
      type="info"
      :closable="false"
      show-icon
    />

    <el-empty v-if="!loading && groups.length === 0" description="请先选择目标项目/区域，或点击「新增动态配置」" />

    <el-card v-for="g in groups" :key="g.name" shadow="never" class="group-card">
      <template #header>
        <div class="group-header">
          <span class="panel-title">{{ g.name }}</span>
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

      <el-form label-width="180px" class="config-form">
        <el-form-item v-for="c in g.items" :key="c.key">
          <template #label>
            <span class="cfg-label">
              {{ c.label }}
              <el-tag v-if="scopeMode !== 'GLOBAL'" size="small" :type="c.inherited ? 'info' : 'warning'" style="margin-left:4px">
                {{ c.inherited ? '继承' : '已覆盖' }}
              </el-tag>
            </span>
          </template>

          <el-input v-if="c.type === 'string'" v-model="draft[c.key]" :disabled="!canEdit" style="max-width:360px" />
          <el-input-number
            v-else-if="c.type === 'number'"
            :model-value="numVal(c)"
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
          <el-select v-else-if="c.type === 'select'" v-model="draft[c.key]" :disabled="!canEdit" style="min-width:240px">
            <el-option v-for="o in c.options || []" :key="o" :label="o" :value="o" />
          </el-select>

          <span v-if="c.unit" class="cfg-unit">{{ c.unit }}</span>
          <el-button
            v-if="canEdit && ((scopeMode !== 'GLOBAL' && !c.inherited) || (scopeMode === 'GLOBAL' && !c.id.startsWith('cfg-')))"
            link
            type="danger"
            size="small"
            style="margin-left:12px"
            @click="removeOrRevert(c)"
          >{{ scopeMode !== 'GLOBAL' ? '恢复继承' : '删除' }}</el-button>
          <div class="cfg-remark">
            {{ c.remark ? c.remark + ' · ' : '' }}参数键：<code>{{ c.key }}</code>
            <span v-if="c.scopeKind"> · 来源层：{{ c.scopeKind }}</span>
          </div>
        </el-form-item>
      </el-form>
    </el-card>

    <el-dialog v-model="createDialog" title="新增动态系统配置项" width="min(560px, 95vw)">
      <el-form label-width="100px">
        <el-form-item label="目标作用域">
          <el-tag>{{ scopeMode }}{{ selectedProject ? ' / ' + selectedProject : '' }}{{ selectedRegion ? ' / ' + selectedRegion : '' }}{{ selectedSubsystem ? ' / ' + selectedSubsystem : '' }}</el-tag>
        </el-form-item>
        <el-form-item label="配置分组"><el-input v-model="createForm.group" placeholder="如：基础设置 / 运行监测 / 工艺参数" /></el-form-item>
        <el-form-item label="参数键"><el-input v-model="createForm.key" placeholder="如：psms.dispatch.offlineCacheMinutes" /></el-form-item>
        <el-form-item label="参数名称"><el-input v-model="createForm.label" placeholder="如：离线工单缓存时长" /></el-form-item>
        <el-form-item label="数据类型">
          <el-select v-model="createForm.type" style="width:100%">
            <el-option value="string" label="文本 (string)" />
            <el-option value="number" label="数值 (number)" />
            <el-option value="boolean" label="开关 (boolean: true/false)" />
            <el-option value="select" label="下拉枚举 (select)" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="createForm.type === 'select'" label="可选项">
          <el-input v-model="createForm.optionsText" placeholder="逗号分隔，如：模式A,模式B" />
        </el-form-item>
        <el-form-item label="默认值"><el-input v-model="createForm.value" /></el-form-item>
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
.config-page { display: flex; flex-direction: column; gap: 14px; max-width: 1080px; }
.toolbar-row { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; }
.toolbar-left, .toolbar-right { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.scope-title { font-size: 13px; font-weight: 600; color: var(--iam-text-strong); }
.scope-hint { margin-top: 8px; font-size: 12px; color: var(--iam-text-muted); }
.group-card .panel-title { font-size: 15px; font-weight: 600; color: var(--iam-text-strong); }
.group-header { display: flex; align-items: center; justify-content: space-between; }
.cfg-label { font-size: 13px; color: var(--iam-text-base); }
.cfg-unit { margin-left: 10px; font-size: 12px; color: var(--iam-text-muted); }
.cfg-remark { width: 100%; font-size: 11px; color: var(--iam-text-muted); margin-top: 4px; line-height: 1.5; }
</style>
