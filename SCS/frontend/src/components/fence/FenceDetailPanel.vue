<script setup lang="ts">
import { shallowRef, useId, watch } from 'vue'
import { Check, CircleClose, Close, Edit, RefreshRight, UploadFilled } from '@element-plus/icons-vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import type { FenceDraft, FencePoint, FenceRecord } from '@/types/fence'
import type { CadRisk } from '@/types/sitePlan'
import { SNAP_RADIUS_PX, type SnapMode } from './fenceGeometry'

const group = useId()
const eastOffset = shallowRef(0)
const northOffset = shallowRef(0)
const cadRiskCollapsed = shallowRef(false)

const props = withDefaults(defineProps<{
  fence: FenceRecord | undefined
  editing: boolean
  isEditingExisting?: boolean
  draft: FenceDraft
  pointCount: number
  selectedPoint?: FencePoint | undefined
  selectedVertexIndex?: number | null
  snapMode?: SnapMode
  snapThresholdPx?: number
  geometryMetrics?: { area: number; perimeter: number } | null
  cadRisks?: CadRisk[]
  deviceOptions?: Array<{ id: string; name: string; type?: string; status?: string }>
}>(), { isEditingExisting: false, selectedVertexIndex: null, snapMode: 'auto', snapThresholdPx: SNAP_RADIUS_PX, geometryMetrics: null, cadRisks: () => [], deviceOptions: () => [] })

const emit = defineEmits<{
  'update:draft': [draft: FenceDraft]
  edit: []
  cancel: []
  save: []
  review: []
  publish: []
  disable: []
  enable: []
  fail: []
  retry: []
  'update:snapMode': [mode: SnapMode]
  nudge: [eastMetres: number, northMetres: number]
  'use-cad-risk': [riskId: string]
}>()

function applyNudge(): void {
  if (props.selectedVertexIndex == null) return
  emit('nudge', Number(eastOffset.value) || 0, Number(northOffset.value) || 0)
}

function selectCadRisk(riskId: string): void {
  cadRiskCollapsed.value = true
  emit('use-cad-risk', riskId)
}

watch([() => props.selectedVertexIndex, () => props.selectedPoint, () => props.editing], () => {
  eastOffset.value = 0
  northOffset.value = 0
})
watch([() => props.editing, () => props.isEditingExisting], () => {
  cadRiskCollapsed.value = false
})

function areaLabel(value: number): string {
  return value >= 10000 ? `${(value / 10000).toFixed(2)} 万㎡` : `${value.toFixed(2)} ㎡`
}

const snapModes: Array<{ mode: SnapMode; label: string }> = [
  { mode: 'auto', label: '顶点/边' },
  { mode: 'vertex', label: '仅顶点' },
  { mode: 'edge', label: '仅边' },
  { mode: 'free', label: '自由' },
]
</script>

<template>
  <aside class="fence-detail-card dashboard-card">
    <template v-if="editing">
      <header class="fence-panel-heading">
        <div>
          <span>{{ isEditingExisting ? 'EDIT GEOFENCE' : 'NEW GEOFENCE' }}</span>
          <h2>{{ isEditingExisting ? '编辑电子围栏' : '新建电子围栏' }}</h2>
          <p>{{ isEditingExisting ? '调整围栏参数与外围逻辑缓冲区隔离带' : '在地图上点击至少 3 个点形成闭合多边形' }}</p>
        </div>
        <b>{{ pointCount }} 点</b>
      </header>

      <div class="fence-form">
        <fieldset class="fence-edit-tools">
          <legend>CAD 吸附（屏幕 {{ snapThresholdPx }} px 内）</legend>
          <div class="snap-mode-list">
            <label v-for="item in snapModes" :key="item.mode">
              <input
                type="radio"
                :name="group"
                :value="item.mode"
                :checked="snapMode === item.mode"
                @change="$emit('update:snapMode', item.mode)"
              >
              <span>{{ item.label }}</span>
            </label>
          </div>
          <p class="fence-edit-help">加点和拖动时优先吸附所选目标。方向键和米制精调不吸附。</p>
        </fieldset>

        <fieldset v-if="!isEditingExisting" class="cad-risk-references">
          <legend>CAD 风险参考轮廓</legend>
          <p class="fence-edit-help">仅展示单块、无孔且通过边界校验的参考面。选择后只载入新建初稿，不会自动保存、送审或发布。</p>
          <div v-if="cadRisks.length && !cadRiskCollapsed" class="cad-risk-list">
            <button v-for="risk in cadRisks" :key="risk.id" type="button" class="cad-risk-option" @click="selectCadRisk(risk.id)">
              <span class="cad-risk-option__title"><b>{{ risk.name }}</b><small>{{ risk.category }}</small></span>
              <span class="cad-risk-option__note">{{ risk.note }}</span>
              <span v-if="risk.aliases?.length" class="cad-risk-option__alias">CAD 别名：{{ risk.aliases.join('、') }}</span>
            </button>
          </div>
          <button v-else-if="cadRiskCollapsed" type="button" class="cad-risk-reopen" @click="cadRiskCollapsed = false">已载入 CAD 轮廓，可更换参考</button>
          <p v-else class="cad-risk-empty">暂无符合条件的 CAD 风险参考轮廓</p>
          <p class="cad-risk-warning">CAD 不提供缓冲距离、时间或班组建议。以上字段须由现场人员人工核定，不能沿用演示值。</p>
        </fieldset>

        <section class="fence-geometry-summary" aria-label="围栏几何量">
          <div><span>面积</span><b>{{ geometryMetrics ? areaLabel(geometryMetrics.area) : pointCount < 3 ? '待闭合' : '无效' }}</b></div>
          <div><span>周长</span><b>{{ geometryMetrics ? `${geometryMetrics.perimeter.toFixed(2)} 米` : pointCount < 3 ? '待闭合' : '无效' }}</b></div>
        </section>

        <p v-if="pointCount >= 3 && !geometryMetrics" role="status" class="invalid-boundary">请检查顶点重合、共线或边界自交</p>
        <section class="fence-vertex-adjust" :aria-labelledby="group">
          <div class="fence-vertex-adjust__heading">
            <b :id="group">选中顶点精调</b>
            <span>{{ selectedVertexIndex == null ? '请在地图上选择顶点' : `顶点 ${selectedVertexIndex + 1}` }}</span>
          </div>
          <div class="fence-vertex-adjust__fields" @keydown.enter.prevent="applyNudge">
            <label>向东偏移（米）<input v-model.number="eastOffset" type="number" step="0.1" :disabled="selectedVertexIndex == null" /></label>
            <label>向北偏移（米）<input v-model.number="northOffset" type="number" step="0.1" :disabled="selectedVertexIndex == null" /></label>
          </div>
          <button type="button" :disabled="selectedVertexIndex == null" @click="applyNudge">应用相对移动</button>
          <small>正值向东、向北，负值向西、向南。</small>
        </section>

        <label>
          围栏名称
          <el-input :model-value="draft.name" placeholder="例如：作业警戒红线" @update:model-value="$emit('update:draft', { ...draft, name: $event })" />
        </label>
        <label>
          围栏类型
          <el-select :model-value="draft.kind" @update:model-value="$emit('update:draft', { ...draft, kind: $event })">
            <el-option v-for="item in ['危险区域','设备区域','临时围栏','预警区域','授权区域']" :key="item" :label="item" :value="item" />
          </el-select>
        </label>
        <label v-if="draft.kind === '设备区域'">
          关联设备（任一运行时自动激活为禁区）
          <el-select
            :model-value="draft.linkedDeviceIds ?? []"
            multiple
            clearable
            collapse-tags
            collapse-tags-tooltip
            placeholder="留空则仅按设备空间落入判定"
            style="width: 100%"
            @update:model-value="$emit('update:draft', { ...draft, linkedDeviceIds: Array.isArray($event) ? $event : [] })"
          >
            <el-option
              v-for="dev in deviceOptions"
              :key="dev.id"
              :label="`${dev.name}（${dev.id}${dev.status ? ` · ${dev.status}` : ''}）`"
              :value="dev.id"
            />
          </el-select>
          <small style="color: var(--color-text-tertiary); display: block; margin-top: 4px; font-size: 13px;">
            已生效的设备区域在关联设备运行或区域内有设备作业时，自动转为红/橙动态禁区并触发人员越界判定。
          </small>
        </label>
        <label>
          外围逻辑缓冲区（隔离带距离 · 米）
          <el-input-number
            :model-value="draft.bufferDistance"
            :min="1"
            :max="30"
            :step="1"
            controls-position="right"
            style="width: 100%"
            @update:model-value="$emit('update:draft', { ...draft, bufferDistance: $event == null ? undefined : Number($event) })"
          />
          <small style="color: var(--color-text-tertiary); display: block; margin-top: 4px; font-size: 13px;">
            人员进入隔离带时触发黄色手环震动预警。告警与处置规则以现场配置为准，本模块不直接控制设备。距离须人工核定
          </small>
        </label>
        <label>
          风险等级
          <el-select :model-value="draft.riskLevel" @update:model-value="$emit('update:draft', { ...draft, riskLevel: $event })">
            <el-option label="一般" value="一般" />
            <el-option label="严重" value="严重" />
            <el-option label="紧急" value="紧急" />
          </el-select>
        </label>
        <label>
          适用班组
          <el-input :model-value="draft.teams" @update:model-value="$emit('update:draft', { ...draft, teams: $event })" />
        </label>
        <div class="form-two">
          <label>
            开始时间
            <el-input :model-value="draft.startsAt" @update:model-value="$emit('update:draft', { ...draft, startsAt: $event })" />
          </label>
          <label>
            结束时间
            <el-input :model-value="draft.endsAt" @update:model-value="$emit('update:draft', { ...draft, endsAt: $event })" />
          </label>
        </div>
      </div>

      <div class="fence-panel-actions">
        <button type="button" @click="$emit('cancel')">
          <el-icon><Close /></el-icon>取消编辑
        </button>
        <button v-permission="{permission:'safety:fence:edit',menu:'SCS:fences',action:isEditingExisting?'EDIT':'ADD'}" type="button" @click="$emit('save')">
          {{ isEditingExisting ? '保存修改' : '保存草稿' }}
        </button>
        <button v-permission="{permission:'safety:fence:edit',menu:'SCS:fences',action:isEditingExisting?'EDIT':'ADD'}" type="button" class="primary" @click="$emit('review')">
          <el-icon><Check /></el-icon>{{ isEditingExisting ? '保存并提交' : '提交评审' }}
        </button>
      </div>
    </template>

    <template v-else-if="fence">
      <header class="fence-panel-heading">
        <div>
          <span>{{ fence.id }}</span>
          <h2>{{ fence.name }}</h2>
          <p>{{ fence.kind }} · {{ fence.area }}</p>
        </div>
        <StatusBadge :status="fence.status" />
      </header>

      <dl class="fence-detail-list">
        <template v-if="geometryMetrics">
          <div><dt>面积</dt><dd>{{ areaLabel(geometryMetrics.area) }}</dd></div>
          <div><dt>周长</dt><dd>{{ geometryMetrics.perimeter.toFixed(2) }} 米</dd></div>
        </template>
        <div><dt>当前版本</dt><dd>{{ fence.version }}</dd></div>
        <div><dt>状态</dt><dd><StatusBadge :status="fence.status" /></dd></div>
        <template v-if="fence.kind === '设备区域'">
          <div class="wide">
            <dt>动态禁区联动</dt>
            <dd>
              <span :style="{ color: fence.dynamicActive ? '#f56c6c' : '#409eff', fontWeight: 700 }">
                {{ fence.dynamicActive ? '运行中 · 禁入' : '待机 · 允许进入' }}
              </span>
              <small v-if="fence.activeReason" style="color: var(--color-text-secondary); margin-left: 8px;">{{ fence.activeReason }}</small>
            </dd>
          </div>
          <div class="wide">
            <dt>关联设备</dt>
            <dd>{{ fence.linkedDeviceIds?.length ? fence.linkedDeviceIds.map((id) => deviceOptions.find((d) => d.id === id)?.name ? `${deviceOptions.find((d) => d.id === id)!.name}（${id}）` : id).join('、') : '未绑定（仅检测落入区域内的运行设备）' }}</dd>
          </div>
        </template>
        <div class="wide">
          <dt>外围逻辑缓冲区（隔离带）</dt>
          <dd>
            <span style="color: #e6a23c; font-weight: 700;">{{ fence.bufferDistance == null ? '未提供' : `${fence.bufferDistance} 米隔离带` }}</span>
            <small style="color: var(--color-text-tertiary); margin-left: 8px;">(告警与处置规则以现场配置为准，本模块不直接控制设备)</small>
          </dd>
        </div>
        <div><dt>生效时间</dt><dd>{{ fence.effectiveAt }}</dd></div>
        <div><dt>失效时间</dt><dd>{{ fence.expiresAt }}</dd></div>
        <div><dt>适用班组</dt><dd>{{ fence.teams }}</dd></div>
        <div><dt>审批人</dt><dd>{{ fence.approver }}</dd></div>
        <div class="wide">
          <dt>边缘节点下发状态</dt>
          <dd :class="{ warning: fence.edgeSynced < fence.edgeTotal }">
            {{ fence.edgeSynced }} / {{ fence.edgeTotal }} 已同步
          </dd>
        </div>
      </dl>

      <div class="publish-flow">
        <span class="done">草稿</span><i></i><span class="done">待评审</span><i></i>
        <span :class="{ done: fence.status !== '待评审' }">已批准</span><i></i>
        <span :class="{ done: fence.edgeSynced > 0 }">下发节点</span><i></i>
        <span :class="{ done: fence.status === '已生效' }">已生效</span>
      </div>

      <div v-if="fence.status === '版本不一致'" class="edge-warning">
        <b>EDGE-03 版本不一致</b>
        <p>当前规则版本与平台不一致，请重新下发。</p>
        <button v-permission="'safety:fence:publish'" type="button" @click="$emit('retry')">
          <el-icon><RefreshRight /></el-icon>重新下发
        </button>
      </div>

      <div class="edge-node-grid">
        <RouterLink v-for="node in fence.nodes" :key="node.id" :to="{ path: '/operations', query: { node: node.id } }"
          :data-state="node.state" :title="`在运维监控查看 ${node.id}`">
          <i></i>{{ node.id }}
          <b>{{ node.state === 'success' ? '✓' : node.state === 'failed' ? '失败' : node.state === 'syncing' ? '下发中' : '待下发' }}</b>
        </RouterLink>
      </div>

      <div class="fence-related-links">
        <RouterLink :to="{ path: '/alarms', query: { keyword: fence.id } }">查看该围栏相关告警 →</RouterLink>
      </div>

      <div class="fence-panel-actions">
        <button v-if="fence.status !== '已停用'" v-permission="{permission:'safety:fence:edit',menu:'SCS:fences',action:'EDIT'}" type="button" @click="$emit('edit')">
          <el-icon><Edit /></el-icon>编辑围栏
        </button>
        <button v-if="fence.status === '已停用'" v-permission="{permission:'safety:fence:edit',menu:'SCS:fences',action:'EDIT'}" type="button" class="primary" @click="$emit('enable')">
          <el-icon><RefreshRight /></el-icon>重新启用
        </button>
        <button v-if="['已生效','版本不一致','待发布'].includes(fence.status)" v-permission="{permission:'safety:fence:edit',menu:'SCS:fences',action:'EDIT'}" type="button" class="danger" @click="$emit('disable')">
          <el-icon><CircleClose /></el-icon>停用围栏
        </button>
        <button v-if="fence.status === '已生效'" v-permission="{permission:'safety:fence:edit',menu:'SCS:fences',action:'EDIT',adapted:false}" type="button" @click="$emit('fail')">模拟下发失败</button>
        <button v-if="fence.status === '草稿'" v-permission="{permission:'safety:fence:edit',menu:'SCS:fences',action:'EDIT'}" type="button" class="primary" @click="$emit('review')">
          <el-icon><Check /></el-icon>提交评审
        </button>
        <button v-else-if="['待发布','待评审'].includes(fence.status)" v-permission="'safety:fence:publish'" type="button" class="primary" @click="$emit('publish')">
          <el-icon><UploadFilled /></el-icon>发布
        </button>
      </div>
    </template>

    <div v-else class="fence-detail-empty">
      <p>暂无选中的围栏</p>
      <small>从左侧选择围栏；已停用的围栏可通过列表底部开关查看</small>
    </div>
  </aside>
</template>

<style scoped>
.fence-detail-card { overflow-y: auto; }
.fence-edit-tools { min-width: 0; margin: 0; padding: 0; border: 0; }
.fence-edit-tools legend, .fence-vertex-adjust__heading { font-size: 13px; font-weight: 650; }
.snap-mode-list { display: grid; grid-template-columns: 1.4fr repeat(3, 1fr); margin-top: 8px; font-size: 12px; }
.snap-mode-list label { position: relative; cursor: pointer; }
.snap-mode-list input { position: absolute; opacity: 0; }
.snap-mode-list span { display: grid; place-items: center; min-height: 32px; border: 1px solid var(--color-border); }
.snap-mode-list :checked + span { background: var(--color-primary-soft); color: #155b91; border-color: currentColor; }
.snap-mode-list :focus-visible + span { outline: 2px solid #155b91; outline-offset: -3px; }
.fence-edit-help, .fence-vertex-adjust small, .invalid-boundary { display: block; margin: 6px 0 10px; color: var(--color-text-secondary); font-size: 12px; line-height: 1.5; }
.invalid-boundary { color: #ad2e23; }
.cad-risk-references { min-width: 0; margin: 0 0 12px; padding: 10px; border: 1px solid var(--color-border); border-radius: 8px; }
.cad-risk-references legend { padding: 0 4px; font-size: 13px; font-weight: 650; }
.cad-risk-list { display: grid; gap: 6px; max-height: 220px; overflow-y: auto; }
.cad-risk-option { display: grid; gap: 3px; width: 100%; padding: 8px; text-align: left; color: var(--color-text-primary); background: var(--color-primary-faint); border: 1px solid var(--color-border); border-radius: 6px; cursor: pointer; }
.cad-risk-option:hover, .cad-risk-option:focus-visible { border-color: #155b91; outline: 0; }
.cad-risk-option__title { display: flex; justify-content: space-between; gap: 8px; font-size: 12px; }
.cad-risk-option__title small, .cad-risk-option__alias { color: var(--color-text-secondary); font-size: 13px; }
.cad-risk-option__note { color: var(--color-text-secondary); font-size: 13px; line-height: 1.4; }
.cad-risk-warning { margin: 8px 0 0; color: #8b5e00; font-size: 13px; line-height: 1.45; }
.cad-risk-empty { margin: 8px 0; color: var(--color-text-secondary); font-size: 12px; }
.cad-risk-reopen { width: 100%; padding: 7px 8px; text-align: left; color: #155b91; background: var(--color-primary-faint); border: 1px solid var(--color-border); border-radius: 6px; cursor: pointer; font-size: 13px; }
.fence-geometry-summary, .fence-vertex-adjust__fields { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; font-size: 12px; }
.fence-geometry-summary { background: var(--color-primary-faint); padding: 10px; font-variant-numeric: tabular-nums; }
.fence-geometry-summary b { display: block; margin-top: 4px; font-size: 14px; }
.fence-vertex-adjust { margin-bottom: 12px; border-bottom: 1px solid var(--color-border); }
.fence-vertex-adjust__heading { display: flex; justify-content: space-between; margin: 12px 0 8px; }
.fence-vertex-adjust__heading span { color: #155b91; font-size: 12px; }
.fence-vertex-adjust input { width: 100%; min-height: 36px; padding: 0 8px; border: 1px solid var(--color-border); border-radius: 8px; margin-top: 4px; font-size: 14px; }
.fence-vertex-adjust button { width: 100%; margin-top: 8px; min-height: 32px; color: #155b91; background: var(--color-primary-soft); border: 0; border-radius: 6px; cursor: pointer; }
.fence-vertex-adjust button:disabled { opacity: .55; cursor: default; }
.fence-form + .fence-panel-actions { grid-template-columns: 1fr 1fr 1.2fr; gap: 4px; padding-inline: 10px; }
.fence-form + .fence-panel-actions button { padding: 0 3px; font-size: 13px; }
.fence-related-links { padding: 0 15px 10px; }
.fence-related-links a { display: block; padding: 8px 10px; border-radius: 9px; color: var(--color-primary); background: var(--color-primary-soft); font-size: 13px; font-weight: 650; text-align: center; }
.fence-related-links a:hover { background: #e8f3ff; }
</style>
