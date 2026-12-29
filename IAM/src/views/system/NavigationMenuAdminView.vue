<script setup lang="ts">
import { onMounted, reactive, ref, computed } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox, type FormInstance } from 'element-plus'
import {
  iamApi,
  type NavigationMenuRow,
  type NavigationMenuUpdatePayload,
} from '@/api/iam'
import { scopeApi, type Operation } from '@/api/scope'
import { useAuthStore } from '@/stores/auth'

const router = useRouter()
const auth = useAuthStore()
const rows = ref<NavigationMenuRow[]>([])
const operations = ref<Operation[]>([])
const loading = ref(false)
const dialog = ref(false)
const actionDialog = ref(false)
const saving = ref(false)
const formRef = ref<FormInstance>()
const editing = ref<NavigationMenuRow | null>(null)
const actionTarget = ref<NavigationMenuRow | null>(null)
const selectedActions = ref<string[]>([])
const appFilter = ref('')
const keyword = ref('')
const treeMode = ref(true)

const ICON_OPTIONS = [
  'Menu', 'Monitor', 'View', 'DataBoard', 'Aim', 'Setting', 'Operation',
  'UserFilled', 'Avatar', 'Link', 'DataAnalysis', 'Collection', 'Document',
  'Box', 'Tools', 'Warning', 'Lock', 'Grid', 'Compass', 'List',
]

const form = reactive({
  appCode: '',
  stableMenuKey: '',
  parentStableMenuKey: '',
  menuKind: 'PAGE',
  menuName: '',
  projectedDisplayTitle: '',
  entryMode: 'SPA_ROUTE',
  entryPath: '',
  routePath: '',
  pageKey: '',
  tabKey: '',
  icon: 'Menu',
  componentPath: '',
  groupLabel: '',
  visible: 1,
  enabled: 1,
  navEligible: 1,
  featureStatus: 'PARTIAL',
  unavailableReason: '',
})

const appCodes = computed(() => [...new Set(rows.value.map(r => r.appCode))].sort())

const filteredRows = computed(() => {
  let list = rows.value
  if (appFilter.value) list = list.filter(r => r.appCode === appFilter.value)
  const kw = keyword.value.trim().toLowerCase()
  if (kw) {
    list = list.filter(r =>
      r.stableMenuKey.toLowerCase().includes(kw)
      || r.menuName.toLowerCase().includes(kw)
      || (r.entryPath || '').toLowerCase().includes(kw)
      || (r.routePath || '').toLowerCase().includes(kw),
    )
  }
  return list
})

const treeRows = computed<NavigationMenuRow[]>(() => {
  if (!treeMode.value || keyword.value.trim()) return filteredRows.value
  const map = new Map<string, NavigationMenuRow>()
  const roots: NavigationMenuRow[] = []
  for (const r of filteredRows.value) {
    map.set(r.stableMenuKey, { ...r, children: [] })
  }
  for (const node of map.values()) {
    const parent = node.parentStableMenuKey ? map.get(node.parentStableMenuKey) : undefined
    if (parent && parent.stableMenuKey !== node.stableMenuKey) {
      parent.children!.push(node)
    } else {
      roots.push(node)
    }
  }
  return roots
})

const canEdit = computed(() => auth.canManageNavigation || auth.permCodes.has('iam:menu:sync:execute'))
const parents = computed(() =>
  rows.value.filter(r =>
    r.appCode === form.appCode
    && ['APP', 'DIRECTORY'].includes(r.menuKind)
    && r.stableMenuKey !== editing.value?.stableMenuKey,
  ),
)

const stats = computed(() => {
  const list = filteredRows.value
  const pages = list.filter(r => r.menuKind === 'PAGE')
  return {
    apps: new Set(list.map(r => r.appCode)).size,
    total: list.length,
    pages: pages.length,
    navigable: pages.filter(r => r.navEligible === 1 && r.enabled === 1 && r.visible === 1).length,
  }
})

async function load() {
  loading.value = true
  try {
    rows.value = await iamApi.navigationMenus()
    const codes = [...new Set(rows.value.map(r => r.appCode))].sort()
    if (codes.length === 1 && !appFilter.value) {
      appFilter.value = codes[0]
    }
    if (auth.canManageScope) {
      try {
        const ov = await scopeApi.overview()
        operations.value = ov.operations || []
      } catch {
        // 兼容未启用 V2 范围管理时的兜底操作码列表
      }
    }
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '导航菜单加载失败')
  } finally {
    loading.value = false
  }
}
onMounted(load)

function openEdit(row: NavigationMenuRow) {
  editing.value = row
  Object.assign(form, {
    appCode: row.appCode,
    stableMenuKey: row.stableMenuKey,
    parentStableMenuKey: row.parentStableMenuKey || '',
    menuKind: row.menuKind,
    menuName: row.menuName || '',
    projectedDisplayTitle: row.projectedDisplayTitle || '',
    entryMode: row.entryMode || (row.menuKind === 'PAGE' ? 'SPA_ROUTE' : 'NONE'),
    entryPath: row.entryPath || '',
    routePath: row.routePath || '',
    pageKey: row.pageKey || '',
    tabKey: row.tabKey || '',
    icon: row.icon || 'Menu',
    componentPath: row.componentPath || '',
    groupLabel: row.groupLabel || '',
    visible: Number(row.visible),
    enabled: Number(row.enabled),
    navEligible: Number(row.navEligible),
    featureStatus: row.featureStatus || 'PARTIAL',
    unavailableReason: row.unavailableReason || '',
  })
  dialog.value = true
}

function openCreate(parentRow?: NavigationMenuRow) {
  editing.value = null
  const appCode = parentRow?.appCode || appFilter.value || appCodes.value[0] || ''
  const parentKey = parentRow && ['APP', 'DIRECTORY'].includes(parentRow.menuKind)
    ? parentRow.stableMenuKey
    : 'APP:' + appCode
  Object.assign(form, {
    appCode,
    stableMenuKey: appCode + ':',
    parentStableMenuKey: parentKey,
    menuKind: 'PAGE',
    menuName: '',
    projectedDisplayTitle: '',
    entryMode: 'SPA_ROUTE',
    entryPath: '',
    routePath: '',
    pageKey: '',
    tabKey: '',
    icon: 'Menu',
    componentPath: '',
    groupLabel: '',
    visible: 1,
    enabled: 0,
    navEligible: 0,
    featureStatus: 'PENDING_VERIFICATION',
    unavailableReason: '',
  })
  dialog.value = true
}

async function save() {
  if (!form.menuName.trim() || (!form.parentStableMenuKey && form.menuKind !== 'APP')) {
    ElMessage.error('请填写菜单名并选择父节点')
    return
  }
  await formRef.value?.validate()
  saving.value = true
  try {
    if (!editing.value) {
      await iamApi.createNavigationMenu({
        appCode: form.appCode,
        stableMenuKey: form.stableMenuKey,
        parentStableMenuKey: form.parentStableMenuKey,
        menuKind: form.menuKind,
        menuName: form.menuName,
        projectedDisplayTitle: form.projectedDisplayTitle,
        entryMode: form.entryMode,
        routePath: form.routePath,
        entryPath: form.entryPath,
        pageKey: form.pageKey,
        tabKey: form.tabKey,
        icon: form.icon,
        componentPath: form.componentPath,
        groupLabel: form.groupLabel,
      })
      ElMessage.success('菜单已创建，可继续配置动作并发布')
      dialog.value = false
      await load()
      return
    }
    const payload: NavigationMenuUpdatePayload = {
      ...(form.menuKind !== 'APP' ? { parentStableMenuKey: form.parentStableMenuKey } : {}),
      rowVersion: editing.value.rowVersion,
      menuName: form.menuName,
      projectedDisplayTitle: form.projectedDisplayTitle,
      entryMode: form.entryMode,
      entryPath: form.entryPath,
      routePath: form.routePath,
      pageKey: form.pageKey,
      tabKey: form.tabKey,
      icon: form.icon,
      componentPath: form.componentPath,
      groupLabel: form.groupLabel,
      visible: form.visible,
      enabled: form.enabled,
      navEligible: form.navEligible,
      featureStatus: form.featureStatus,
      unavailableReason: form.unavailableReason,
    }
    await iamApi.updateNavigationMenu(editing.value.stableMenuKey, payload)
    ElMessage.success('导航菜单已更新')
    dialog.value = false
    await load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败')
  } finally {
    saving.value = false
  }
}

async function reorder(row: NavigationMenuRow, direction: 'UP' | 'DOWN') {
  try {
    await iamApi.reorderNavigationMenu(row.stableMenuKey, direction)
    ElMessage.success(direction === 'UP' ? '已上移' : '已下移')
    await load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '排序调整失败')
  }
}

async function archive(row: NavigationMenuRow) {
  try {
    await ElMessageBox.confirm(
      `确认归档菜单「${row.menuName}」(${row.stableMenuKey})？归档后不再参与导航投影，数据库保留审计记录。`,
      '归档导航菜单',
      { type: 'warning', confirmButtonText: '确认归档', cancelButtonText: '取消' },
    )
    await iamApi.archiveNavigationMenu(row.stableMenuKey)
    ElMessage.success('菜单已归档')
    await load()
  } catch (e) {
    if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '归档失败')
  }
}

function openActions(row: NavigationMenuRow) {
  actionTarget.value = row
  selectedActions.value = [...(row.actions || [])]
  actionDialog.value = true
}

async function saveActions() {
  if (!actionTarget.value) return
  saving.value = true
  try {
    await iamApi.batchNavigationMenuActions(actionTarget.value.stableMenuKey, selectedActions.value)
    ElMessage.success('菜单动作配置已保存并同步权限绑定')
    actionDialog.value = false
    await load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '保存菜单动作失败')
  } finally {
    saving.value = false
  }
}

const availableOperationCodes = computed(() => {
  if (operations.value.length > 0) {
    return operations.value.filter(o => o.status === 'active')
  }
  return [
    { op_code: 'VIEW', op_name: '查看', op_category: 'READ', effect_kind: 'READ', allow_readonly: true, status: 'active' },
    { op_code: 'ADD', op_name: '新增', op_category: 'WRITE', effect_kind: 'WRITE', allow_readonly: false, status: 'active' },
    { op_code: 'EDIT', op_name: '编辑', op_category: 'WRITE', effect_kind: 'WRITE', allow_readonly: false, status: 'active' },
    { op_code: 'DELETE', op_name: '删除', op_category: 'WRITE', effect_kind: 'WRITE', allow_readonly: false, status: 'active' },
    { op_code: 'EXPORT', op_name: '导出', op_category: 'EXPORT', effect_kind: 'EXPORT', allow_readonly: true, status: 'active' },
    { op_code: 'CONFIRM', op_name: '审批/确认', op_category: 'WRITE', effect_kind: 'WRITE', allow_readonly: false, status: 'active' },
  ]
})
</script>

<template>
  <div class="nav-admin">
    <div class="summary-bar">
      <el-card shadow="never" class="stat-card"><div class="stat-label">纳管子系统</div><div class="stat-val">{{ stats.apps }}</div></el-card>
      <el-card shadow="never" class="stat-card"><div class="stat-label">有效菜单节点</div><div class="stat-val">{{ stats.total }}</div></el-card>
      <el-card shadow="never" class="stat-card"><div class="stat-label">功能页面数</div><div class="stat-val">{{ stats.pages }}</div></el-card>
      <el-card shadow="never" class="stat-card"><div class="stat-label">已发布可导航</div><div class="stat-val ok">{{ stats.navigable }}</div></el-card>
    </div>

    <el-card shadow="never">
      <template #header>
        <div class="header">
          <div>
            <div class="title">全系统动态菜单与配置中心</div>
            <div class="subtitle">统一编排各子系统（含 DTS/IAM/SYS）树形菜单层级、入口模式、图标、排序、发布状态与操作动作绑定。</div>
          </div>
          <div class="actions">
            <el-input v-model="keyword" clearable placeholder="检索菜单名/键/路径" size="small" style="width:180px" />
            <el-select v-model="appFilter" clearable placeholder="全部系统" size="small" style="width:130px">
              <el-option v-for="code in appCodes" :key="code" :label="code" :value="code" />
            </el-select>
            <el-switch v-model="treeMode" active-text="树形" inactive-text="平铺" size="small" />
            <el-button v-if="auth.canManageNavigation" size="small" @click="router.push('/system/addresses')">访问地址</el-button>
            <el-button v-if="auth.canManageScope" size="small" @click="router.push('/system/scope-management')">项目与子系统登记</el-button>
            <el-button size="small" :loading="loading" @click="load">刷新</el-button>
            <el-button v-if="canEdit" size="small" type="primary" @click="openCreate()">新增菜单</el-button>
          </div>
        </div>
      </template>

      <el-table
        v-loading="loading"
        :data="treeRows"
        row-key="stableMenuKey"
        :tree-props="{ children: 'children' }"
        default-expand-all
        border
        stripe
        size="small"
      >
        <el-table-column prop="menuName" label="菜单名称" min-width="190">
          <template #default="{ row }">
            <span class="menu-name-cell">
              <el-tag size="small" :type="row.menuKind === 'APP' ? 'danger' : row.menuKind === 'DIRECTORY' ? 'warning' : 'primary'" effect="plain">
                {{ row.menuKind }}
              </el-tag>
              <strong>{{ row.menuName }}</strong>
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="appCode" label="系统" width="76" />
        <el-table-column prop="stableMenuKey" label="稳定菜单键" min-width="170" />
        <el-table-column prop="entryMode" label="入口模式" width="108" />
        <el-table-column prop="entryPath" label="入口路径" min-width="165" show-overflow-tooltip />
        <el-table-column prop="siblingSortOrder" label="排序" width="60" align="center" />
        <el-table-column prop="featureStatus" label="发布状态" width="115">
          <template #default="{ row }">
            <el-tag
              size="small"
              :type="row.featureStatus === 'READY' ? 'success' : row.featureStatus === 'PARTIAL' ? 'warning' : 'info'"
            >
              {{ row.featureStatus }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="已绑动作" min-width="140">
          <template #default="{ row }">
            <div class="action-tags">
              <el-tag v-for="op in (row.actions || [])" :key="op" size="small" type="info">{{ op }}</el-tag>
              <span v-if="!(row.actions && row.actions.length)" class="muted">—</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="可见/启用/导航" width="110" align="center">
          <template #default="{ row }">
            {{ row.visible }} / {{ row.enabled }} / {{ row.navEligible }}
          </template>
        </el-table-column>
        <el-table-column v-if="canEdit" label="操作" width="235" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
            <el-button v-if="row.menuKind !== 'PAGE'" link type="primary" size="small" @click="openCreate(row)">+子项</el-button>
            <el-button v-if="row.menuKind === 'PAGE'" link type="success" size="small" @click="openActions(row)">动作</el-button>
            <el-button v-if="row.menuKind !== 'APP'" link size="small" @click="reorder(row, 'UP')">上移</el-button>
            <el-button v-if="row.menuKind !== 'APP'" link size="small" @click="reorder(row, 'DOWN')">下移</el-button>
            <el-button v-if="row.menuKind !== 'APP'" link type="danger" size="small" @click="archive(row)">归档</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog v-model="dialog" :title="editing ? '编辑导航菜单' : '新增导航菜单'" width="min(620px, 95vw)">
      <el-form ref="formRef" :model="form" label-width="105px" size="default">
        <template v-if="!editing">
          <el-form-item label="所属系统">
            <el-select v-model="form.appCode" style="width:100%" @change="form.parentStableMenuKey='APP:'+form.appCode;form.stableMenuKey=form.appCode+':'">
              <el-option v-for="code in appCodes" :key="code" :value="code" :label="code" />
            </el-select>
          </el-form-item>
          <el-form-item label="稳定菜单键"><el-input v-model="form.stableMenuKey" maxlength="128" placeholder="如 DTS:replay" /></el-form-item>
          <el-form-item label="节点类型">
            <el-select v-model="form.menuKind" style="width:100%">
              <el-option value="DIRECTORY" label="目录（DIRECTORY）" />
              <el-option value="PAGE" label="功能页（PAGE）" />
            </el-select>
          </el-form-item>
        </template>
        <el-form-item v-if="form.menuKind !== 'APP'" label="父节点">
          <el-select v-model="form.parentStableMenuKey" style="width:100%" filterable>
            <el-option v-for="p in parents" :key="p.stableMenuKey" :value="p.stableMenuKey" :label="p.menuName + ' (' + p.stableMenuKey + ')'" />
          </el-select>
        </el-form-item>
        <el-form-item label="菜单名"><el-input v-model="form.menuName" /></el-form-item>
        <el-form-item label="展示标题"><el-input v-model="form.projectedDisplayTitle" placeholder="留空默认与菜单名一致" /></el-form-item>
        <el-form-item v-if="form.menuKind === 'PAGE'" label="入口跳转模式">
          <el-select v-model="form.entryMode" style="width:100%">
            <el-option value="SPA_ROUTE" label="SPA_ROUTE（前端路由）" />
            <el-option value="PAGE_KEY" label="PAGE_KEY（单页参数键）" />
            <el-option value="TAB" label="TAB（标签页）" />
            <el-option value="EXTERNAL_ROUTE" label="EXTERNAL_ROUTE（外部路径）" />
          </el-select>
        </el-form-item>
        <el-form-item label="入口路径"><el-input v-model="form.entryPath" placeholder="如 /dts/bigscreen" /></el-form-item>
        <el-form-item label="路由路径"><el-input v-model="form.routePath" placeholder="如 /bigscreen" /></el-form-item>
        <el-form-item v-if="form.entryMode === 'PAGE_KEY'" label="Page Key"><el-input v-model="form.pageKey" /></el-form-item>
        <el-form-item v-if="form.entryMode === 'TAB'" label="Tab Key"><el-input v-model="form.tabKey" /></el-form-item>
        <el-form-item label="菜单图标">
          <el-select v-model="form.icon" filterable allow-create clearable style="width:100%">
            <el-option v-for="ic in ICON_OPTIONS" :key="ic" :label="ic" :value="ic" />
          </el-select>
        </el-form-item>
        <el-form-item label="组件/分组">
          <div style="display:flex;gap:8px;width:100%">
            <el-input v-model="form.componentPath" placeholder="前端组件路径（可选）" />
            <el-input v-model="form.groupLabel" placeholder="分组标签（可选）" />
          </div>
        </el-form-item>
        <el-form-item v-if="editing" label="发布状态">
          <el-select v-model="form.featureStatus" style="width:100%">
            <el-option label="READY（正式就绪）" value="READY" />
            <el-option label="PARTIAL（部分可用）" value="PARTIAL" />
            <el-option label="PENDING_VERIFICATION（待验证）" value="PENDING_VERIFICATION" />
            <el-option label="PLANNED（规划中）" value="PLANNED" />
          </el-select>
        </el-form-item>
        <el-form-item label="不可用原因"><el-input v-model="form.unavailableReason" type="textarea" :rows="2" /></el-form-item>
        <el-form-item v-if="editing" label="发布开关">
          <div style="display:flex;gap:20px;align-items:center">
            <span>可见 <el-switch v-model="form.visible" :active-value="1" :inactive-value="0" /></span>
            <span>启用 <el-switch v-model="form.enabled" :active-value="1" :inactive-value="0" /></span>
            <span>可导航 <el-switch v-model="form.navEligible" :disabled="form.menuKind !== 'PAGE'" :active-value="1" :inactive-value="0" /></span>
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="actionDialog" title="一站式配置菜单可选动作" width="min(540px, 94vw)">
      <div v-if="actionTarget" style="margin-bottom:12px;color:var(--el-text-color-secondary)">
        目标菜单：<strong>{{ actionTarget.menuName }}</strong>（<code>{{ actionTarget.stableMenuKey }}</code>）
      </div>
      <el-checkbox-group v-model="selectedActions" class="action-checks">
        <el-checkbox v-for="op in availableOperationCodes" :key="op.op_code" :value="op.op_code">
          <span>{{ op.op_code }} - {{ op.op_name }}</span>
          <el-tag size="small" :type="op.effect_kind === 'READ' ? 'success' : op.effect_kind === 'EXPORT' ? 'warning' : 'danger'" style="margin-left:6px">
            {{ op.effect_kind }}
          </el-tag>
        </el-checkbox>
      </el-checkbox-group>
      <template #footer>
        <el-button @click="actionDialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveActions">保存动作绑定</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.nav-admin { display: flex; flex-direction: column; gap: 14px; }
.summary-bar { display: grid; grid-template-columns: repeat(4, minmax(120px, 1fr)); gap: 12px; }
.stat-card :deep(.el-card__body) { padding: 14px 16px; }
.stat-label { font-size: 12px; color: var(--el-text-color-secondary); }
.stat-val { font-size: 24px; font-weight: 700; margin-top: 4px; color: var(--el-text-color-primary); }
.stat-val.ok { color: var(--el-color-success); }
.header { display: flex; justify-content: space-between; align-items: center; gap: 16px; flex-wrap: wrap; }
.title { font-size: 16px; font-weight: 600; }
.subtitle { font-size: 12px; color: var(--el-text-color-secondary); margin-top: 4px; }
.actions { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
.menu-name-cell { display: inline-flex; align-items: center; gap: 6px; }
.action-tags { display: flex; flex-wrap: wrap; gap: 4px; }
.muted { color: var(--el-text-color-placeholder); }
.action-checks { display: grid; grid-template-columns: repeat(2, 1fr); gap: 10px; }
</style>
