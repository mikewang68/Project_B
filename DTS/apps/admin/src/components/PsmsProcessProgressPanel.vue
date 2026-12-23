<script setup lang="ts">
import { computed, ref } from 'vue'
import {
  buildPsmsExceptionJumpUrl,
  buildPsmsRecordJumpUrl,
  buildWmsExceptionJumpUrl,
  formatEmptyablePercent,
  formatEmptyableQuantity,
  formatEmptyableText,
  formatPsmsTimestamp,
  type PsmsMergedTaskItem,
  type PsmsNormalizedException,
  type PsmsObservedException,
  type PsmsProgressState,
} from '@/services/psmsProcessClient'

const props = withDefaults(
  defineProps<{
    state: PsmsProgressState
    activeTaskId?: string | null
    psmsPageBaseUrl?: string
    wmsBaseUrl?: string
    compact?: boolean
  }>(),
  {
    activeTaskId: null,
    psmsPageBaseUrl: '',
    wmsBaseUrl: 'https://wms.bpoc.internal/',
    compact: false,
  },
)

const emit = defineEmits<{
  (e: 'select-task', task: PsmsMergedTaskItem): void
}>()

const activeTab = ref<'active' | 'archived'>('active')

const resolvedPsmsBaseUrl = computed(() => props.psmsPageBaseUrl || props.state.psmsPageBaseUrl || 'https://psms.bpoc.internal')

const displayedItems = computed(() => {
  const list = activeTab.value === 'active' ? props.state.activeItems : props.state.archivedItems
  return props.compact ? list.slice(0, 6) : list
})

const refreshSecLabel = computed(() => {
  const sec = props.state.refreshIntervalMs / 1000
  return Number.isInteger(sec) ? `${sec}s` : `${sec.toFixed(1)}s`
})

function getTaskJumpHref(task: PsmsMergedTaskItem): string | null {
  return buildPsmsRecordJumpUrl(resolvedPsmsBaseUrl.value, task.taskId)
}

function getExceptionEntries(task: PsmsMergedTaskItem): PsmsNormalizedException[] {
  if (Array.isArray(task.exceptions) && task.exceptions.length > 0) {
    return task.exceptions
  }
  if (task.exceptionId || task.exception) {
    return [
      {
        exceptionId: task.exceptionId,
        summary: task.exception,
        owner: task.exceptionOwner,
        status: null,
      },
    ]
  }
  return []
}

function getPsmsExceptionHref(ex: PsmsNormalizedException): string | null {
  return buildPsmsExceptionJumpUrl(resolvedPsmsBaseUrl.value, ex.exceptionId, ex.owner)
}

const observedExceptions = computed<PsmsObservedException[]>(() => {
  const list = props.state.observedExceptions ?? []
  return props.compact ? list.slice(0, 6) : list.slice(0, 20)
})

function getObservedExceptionHref(ex: PsmsObservedException): string | null {
  return buildPsmsExceptionJumpUrl(resolvedPsmsBaseUrl.value, ex.exceptionId, 'PSMS')
}

function getWmsExceptionHref(task: PsmsMergedTaskItem, ex: PsmsNormalizedException): string | null {
  if (ex.owner !== 'WMS' || !ex.exceptionId) return null
  return buildWmsExceptionJumpUrl(props.wmsBaseUrl, {
    exceptionId: ex.exceptionId,
    storage: ex.locationCode ?? task.storage,
    location: task.location,
    taskId: task.taskId,
  })
}

function formatLocationSummary(task: PsmsMergedTaskItem): string {
  const parts: string[] = []
  if (task.area) parts.push(`区:${task.area}`)
  if (task.track) parts.push(`股道:${task.track}`)
  if (task.workPosition) parts.push(`工位:${task.workPosition}`)
  if (task.location) parts.push(`位置:${task.location}`)
  if (task.storage) parts.push(`仓位:${task.storage}`)
  if (task.device) parts.push(`设备:${task.device}`)
  return parts.length > 0 ? parts.join(' · ') : '暂无数据'
}

function formatStepSummary(task: PsmsMergedTaskItem): string {
  const stage = formatEmptyableText(task.stage)
  const stepStr = task.step != null ? `第${task.step}步` : '暂无数据'
  const node = formatEmptyableText(task.node)
  if (!task.stage && task.step == null && !task.node) return '暂无数据'
  return `${stage} / ${stepStr} / ${node}`
}
</script>

<template>
  <div class="psms-progress-panel" :class="{ compact }" data-testid="psms-progress-panel">
    <div class="psms-meta-bar">
      <span class="psms-meta-chip" data-testid="psms-revision">
        快照 rev:{{ state.revision !== null ? state.revision : '—' }}
      </span>
      <span class="psms-meta-chip">轮询 {{ refreshSecLabel }}</span>
      <span class="psms-meta-chip" :class="{ stale: state.stale }" data-testid="psms-last-sync">
        {{ state.lastSuccessAt ? `成功 ${state.lastSuccessAt}` : '尚无成功快照' }}
      </span>
    </div>

    <div v-if="!state.enabled" class="psms-banner disabled" data-testid="psms-disabled-banner">
      S1 工艺只读接入已通过开关关闭（{{ state.errorCode || 'PSMS_DISABLED' }}）
    </div>

    <div v-else-if="state.stale" class="psms-banner stale" role="alert" data-testid="psms-stale-banner">
      <b>数据已过期（保留上次完整快照，未切回模拟值）</b>
      <span>{{ state.errorMessage || 'S1 工艺只读接口暂不可达' }}</span>
      <small>最后成功时间：{{ state.lastSuccessAt || '暂无历史成功快照' }}</small>
    </div>

    <div class="psms-tabs" role="tablist" aria-label="工艺工单状态分栏">
      <button
        type="button"
        role="tab"
        :aria-selected="activeTab === 'active'"
        class="psms-tab-btn"
        :class="{ active: activeTab === 'active' }"
        data-testid="psms-tab-active"
        @click="activeTab = 'active'"
      >
        在途工单 ({{ state.counts.active }})
      </button>
      <button
        type="button"
        role="tab"
        :aria-selected="activeTab === 'archived'"
        class="psms-tab-btn"
        :class="{ active: activeTab === 'archived' }"
        data-testid="psms-tab-archived"
        @click="activeTab = 'archived'"
      >
        已归档 ({{ state.counts.archived }})
      </button>
    </div>

    <div v-if="state.loading && !state.hasLoadedOnce" class="psms-empty" data-testid="psms-loading">
      正在只读拉取 S1 工艺计划与执行快照…
    </div>

    <div v-else-if="displayedItems.length === 0" class="psms-empty" data-testid="psms-empty">
      <template v-if="state.regionIsolated">
        当前区域（{{ state.regionId }}）严格隔离，暂无工艺工单数据
      </template>
      <template v-else-if="state.stale && state.items.length === 0">
        上游暂不可达，暂无数据（禁止自动切回模拟值）
      </template>
      <template v-else>
        {{ activeTab === 'active' ? '当前暂无在途工艺工单' : '当前暂无已归档工艺工单' }}
      </template>
    </div>

    <div v-else class="psms-task-list" data-testid="psms-task-list">
      <article
        v-for="task in displayedItems"
        :key="task.taskId"
        class="psms-task-card"
        :class="{
          active: activeTaskId === task.taskId,
          blocked: task.blocked === true,
          archived: task.isArchived,
          hasExc: getExceptionEntries(task).length > 0,
        }"
        :data-task-id="task.taskId"
        @click="emit('select-task', task)"
      >
        <div class="psms-card-head">
          <div class="psms-id-block">
            <strong class="psms-task-id">{{ task.taskId }}</strong>
            <span class="psms-ver-tag">
              原单 {{ formatEmptyableText(task.planId) }}
              <template v-if="task.planVersion">({{ task.planVersion }})</template>
              · 工序{{ task.executionVersion !== null ? `v${task.executionVersion}` : '暂无数据' }}
            </span>
          </div>
          <div class="psms-badges">
            <span v-if="task.blocked === true" class="psms-badge danger">挂起/阻塞</span>
            <span
              class="psms-badge"
              :class="task.isArchived ? 'archived' : task.hasExecution ? 'live' : 'plan-only'"
            >
              {{ task.status ?? (task.hasPlan && !task.hasExecution ? '仅计划(未受理)' : '暂无数据') }}
            </span>
          </div>
        </div>

        <div class="psms-cargo-row">
          <span>
            物料：<b>{{ formatEmptyableText(task.cargo) }}</b>
            <template v-if="task.spec">（{{ task.spec }}）</template>
          </span>
          <span>路径：{{ formatEmptyableText(task.route) }}</span>
          <span>计划量：{{ formatEmptyableQuantity(task.plannedQty, task.unit) }}</span>
        </div>

        <!-- 严格分列展示：工序百分比 / 工艺实际完成量 / 仓储收货量 -->
        <div class="psms-metrics-grid">
          <div class="psms-metric-cell">
            <small>工序百分比</small>
            <b data-testid="metric-progress">{{ formatEmptyablePercent(task.progress) }}</b>
          </div>
          <div class="psms-metric-cell">
            <small>工艺实际完成量</small>
            <b data-testid="metric-completed">{{ formatEmptyableQuantity(task.completedQty, task.unit) }}</b>
          </div>
          <div class="psms-metric-cell">
            <small>仓储收货量</small>
            <b data-testid="metric-received">{{ formatEmptyableQuantity(task.receivedQty, task.unit) }}</b>
          </div>
        </div>

        <div v-if="task.progress !== null" class="psms-bar-track" aria-hidden="true">
          <span
            class="psms-bar-fill"
            :class="{ blocked: task.blocked === true, archived: task.isArchived }"
            :style="{ width: `${Math.max(0, Math.min(100, task.progress))}%` }"
          ></span>
        </div>

        <div class="psms-kv-line">
          <span class="k">当前工序</span>
          <span class="v">{{ formatStepSummary(task) }}</span>
        </div>
        <div class="psms-kv-line">
          <span class="k">位置/装备</span>
          <span class="v">{{ formatLocationSummary(task) }}</span>
        </div>
        <div class="psms-kv-line">
          <span class="k">更新时间</span>
          <span class="v" :title="task.updatedAt ?? ''">{{ formatPsmsTimestamp(task.updatedAt) }}</span>
        </div>

        <div v-if="task.closeReason" class="psms-close-box" data-testid="psms-close-reason">
          关闭/取消原因：{{ task.closeReason }}
        </div>

        <div v-if="task.waitReason" class="psms-wait-box">
          等待原因：{{ task.waitReason }}
        </div>

        <div v-if="getExceptionEntries(task).length > 0" class="psms-exc-list">
          <div
            v-for="(ex, idx) in getExceptionEntries(task)"
            :key="`${task.taskId}-exc-${ex.exceptionId ?? ex.locationCode ?? idx}`"
            class="psms-exc-row"
            :class="{ wms: ex.owner === 'WMS' }"
          >
            <div class="psms-exc-info">
              <span class="psms-exc-owner">{{ ex.owner === 'WMS' ? 'S2 仓储异常' : 'S1 工艺异常' }}</span>
              <b v-if="ex.exceptionId">{{ ex.exceptionId }}</b>
              <span v-if="ex.locationCode">货位:{{ ex.locationCode }}</span>
              <span v-if="ex.countId">盘点:{{ ex.countId }}</span>
              <span v-if="ex.eventId">事件:{{ ex.eventId }}</span>
              <span v-if="ex.summary">{{ ex.summary }}</span>
            </div>
            <a
              v-if="ex.owner !== 'WMS' && getPsmsExceptionHref(ex)"
              :href="getPsmsExceptionHref(ex)!"
              target="_blank"
              rel="noopener noreferrer"
              class="psms-jump-link danger"
              data-testid="psms-exception-jump"
              @click.stop
            >
              查工艺异常 →
            </a>
            <a
              v-else-if="ex.owner === 'WMS' && getWmsExceptionHref(task, ex)"
              :href="getWmsExceptionHref(task, ex)!"
              target="_blank"
              rel="noopener noreferrer"
              class="psms-jump-link wms"
              data-testid="wms-exception-jump"
              @click.stop
            >
              转仓储处理 →
            </a>
            <span v-else class="psms-jump-disabled" data-testid="psms-exc-no-link">
              {{ ex.owner === 'WMS' ? '无仓储正式异常单号(不跳转)' : '无异常号(仅展示原因)' }}
            </span>
          </div>
        </div>

        <div class="psms-card-foot">
          <a
            v-if="getTaskJumpHref(task)"
            :href="getTaskJumpHref(task)!"
            target="_blank"
            rel="noopener noreferrer"
            class="psms-jump-link primary"
            data-testid="psms-task-jump"
            @click.stop
          >
            打开工艺记录 ({{ task.taskId }}) →
          </a>
          <span v-else class="psms-jump-disabled">无有效工单号</span>
          <span v-if="!task.device && !task.storage" class="psms-no-3d-hint">未绑三维装备(不推断位置)</span>
        </div>
      </article>
    </div>

    <!-- 联调复核区：网关/会话轮询期间实际观察到的工艺异常号，恢复清空当前异常后仍可按原 exceptionId 点开复核（非上游全量历史表） -->
    <div
      v-if="observedExceptions.length > 0"
      class="psms-observed-box"
      data-testid="psms-observed-exceptions"
      @click.stop
    >
      <div class="psms-observed-head">
        <b>已观察工艺异常（{{ observedExceptions.length }}）</b>
        <small>网关观察记录 · 恢复后保留原号复核</small>
      </div>
      <ul class="psms-observed-list">
        <li
          v-for="ex in observedExceptions"
          :key="`obs-${ex.taskId}-${ex.exceptionId}`"
          class="psms-observed-item"
          :data-exception-id="ex.exceptionId"
        >
          <div class="psms-observed-meta">
            <b>{{ ex.exceptionId }}</b>
            <span class="psms-observed-state" :class="{ live: ex.isCurrent }">
              {{ ex.isCurrent ? '当前异常' : '历史已恢复/非当前' }}
            </span>
            <small>{{ ex.taskId }} · {{ formatPsmsTimestamp(ex.lastObservedAt) }}</small>
          </div>
          <a
            v-if="getObservedExceptionHref(ex)"
            :href="getObservedExceptionHref(ex)!"
            target="_blank"
            rel="noopener noreferrer"
            class="psms-jump-link danger"
            data-testid="psms-observed-jump"
          >
            复核异常 →
          </a>
          <span v-else class="psms-jump-disabled">无异常号</span>
        </li>
      </ul>
    </div>
  </div>
</template>

<style scoped lang="scss">
.psms-progress-panel {
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 11px;
  color: #e2e8f0;
}

.psms-meta-bar {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  font-size: 10px;
}

.psms-meta-chip {
  padding: 2px 6px;
  border-radius: 4px;
  background: rgba(15, 23, 42, 0.72);
  border: 1px solid rgba(56, 189, 248, 0.25);
  color: #bae6fd;

  &.stale {
    border-color: rgba(245, 158, 11, 0.65);
    color: #fde68a;
  }
}

.psms-banner {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 6px 8px;
  border-radius: 6px;
  font-size: 11px;
  line-height: 1.35;

  &.stale {
    background: rgba(120, 53, 15, 0.45);
    border: 1px solid rgba(245, 158, 11, 0.7);
    color: #fef3c7;

    small {
      color: #fde68a;
      font-size: 10px;
    }
  }

  &.disabled {
    background: rgba(51, 65, 85, 0.55);
    border: 1px solid rgba(148, 163, 184, 0.4);
    color: #cbd5e1;
  }
}

.psms-tabs {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 4px;
}

.psms-tab-btn {
  padding: 4px 6px;
  border-radius: 5px;
  border: 1px solid rgba(56, 189, 248, 0.25);
  background: rgba(15, 23, 42, 0.65);
  color: #94a3b8;
  font-size: 11px;
  cursor: pointer;

  &.active {
    background: rgba(14, 116, 144, 0.45);
    border-color: rgba(56, 189, 248, 0.75);
    color: #f0f9ff;
    font-weight: 600;
  }
}

.psms-empty {
  padding: 10px 8px;
  border-radius: 6px;
  background: rgba(15, 23, 42, 0.5);
  border: 1px dashed rgba(148, 163, 184, 0.35);
  color: #94a3b8;
  text-align: center;
  font-size: 11px;
}

.psms-task-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 300px;
  overflow-y: auto;
  padding-right: 2px;

  .compact & {
    max-height: 220px;
  }
}

.psms-task-card {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 7px 8px;
  border-radius: 6px;
  background: rgba(15, 23, 42, 0.76);
  border: 1px solid rgba(56, 189, 248, 0.25);
  cursor: pointer;
  transition: border-color 0.15s ease;

  &:hover,
  &.active {
    border-color: rgba(56, 189, 248, 0.85);
  }

  &.blocked {
    border-color: rgba(245, 158, 11, 0.75);
  }

  &.hasExc {
    border-color: rgba(239, 68, 68, 0.75);
  }

  &.archived {
    opacity: 0.84;
    border-color: rgba(148, 163, 184, 0.35);
  }
}

.psms-card-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 6px;
}

.psms-id-block {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}

.psms-task-id {
  font-size: 12px;
  color: #f8fafc;
  word-break: break-all;
}

.psms-ver-tag {
  font-size: 10px;
  color: #94a3b8;
}

.psms-badges {
  display: flex;
  flex-wrap: wrap;
  gap: 3px;
  flex: none;
}

.psms-badge {
  padding: 1px 5px;
  border-radius: 4px;
  font-size: 10px;
  font-weight: 600;

  &.live {
    background: rgba(14, 116, 144, 0.55);
    color: #bae6fd;
  }

  &.plan-only {
    background: rgba(51, 65, 85, 0.75);
    color: #cbd5e1;
  }

  &.archived {
    background: rgba(34, 197, 94, 0.2);
    color: #86efac;
  }

  &.danger {
    background: rgba(220, 38, 38, 0.45);
    color: #fecaca;
  }
}

.psms-cargo-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 10.5px;
  color: #cbd5e1;
}

.psms-metrics-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 4px;
}

.psms-metric-cell {
  display: flex;
  flex-direction: column;
  padding: 3px 5px;
  border-radius: 4px;
  background: rgba(30, 41, 59, 0.7);
  border: 1px solid rgba(148, 163, 184, 0.18);

  small {
    font-size: 9.5px;
    color: #94a3b8;
  }

  b {
    font-size: 11px;
    color: #f1f5f9;
  }
}

.psms-bar-track {
  height: 4px;
  border-radius: 999px;
  background: rgba(51, 65, 85, 0.8);
  overflow: hidden;
}

.psms-bar-fill {
  display: block;
  height: 100%;
  background: #38bdf8;
  transition: width 0.25s ease;

  &.blocked {
    background: #f59e0b;
  }

  &.archived {
    background: #22c55e;
  }
}

.psms-kv-line {
  display: flex;
  gap: 6px;
  font-size: 10.5px;
  line-height: 1.35;

  .k {
    flex: none;
    color: #94a3b8;
    min-width: 48px;
  }

  .v {
    color: #e2e8f0;
    word-break: break-word;
  }
}

.psms-close-box {
  padding: 4px 6px;
  border-radius: 4px;
  background: rgba(51, 65, 85, 0.55);
  border-left: 2px solid #94a3b8;
  color: #cbd5e1;
  font-size: 10.5px;
}

.psms-wait-box {
  padding: 4px 6px;
  border-radius: 4px;
  background: rgba(120, 53, 15, 0.4);
  border-left: 2px solid #f59e0b;
  color: #fde68a;
  font-size: 10.5px;
}

.psms-exc-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.psms-exc-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 4px 6px;
  border-radius: 4px;
  background: rgba(127, 29, 29, 0.42);
  border-left: 2px solid #ef4444;

  &.wms {
    background: rgba(30, 58, 138, 0.4);
    border-left-color: #60a5fa;
  }
}

.psms-exc-info {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px;
  font-size: 10.5px;
  color: #fecaca;

  .wms & {
    color: #dbeafe;
  }
}

.psms-exc-owner {
  padding: 0 4px;
  border-radius: 3px;
  background: rgba(15, 23, 42, 0.65);
  font-size: 9.5px;
}

.psms-card-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding-top: 3px;
  border-top: 1px solid rgba(148, 163, 184, 0.16);
}

.psms-jump-link {
  font-size: 10.5px;
  font-weight: 600;
  text-decoration: none;
  white-space: nowrap;

  &.primary {
    color: #38bdf8;
  }

  &.danger {
    color: #fca5a5;
  }

  &.wms {
    color: #93c5fd;
  }

  &:hover {
    text-decoration: underline;
  }
}

.psms-observed-box {
  margin-top: 2px;
  padding: 6px 8px;
  border-radius: 6px;
  background: rgba(15, 23, 42, 0.65);
  border: 1px solid rgba(250, 204, 21, 0.28);

  .psms-observed-head {
    display: flex;
    flex-direction: column;
    gap: 2px;
    margin-bottom: 5px;

    b {
      font-size: 11px;
      color: #fde68a;
    }

    small {
      font-size: 10px;
      color: #94a3b8;
    }
  }

  .psms-observed-list {
    list-style: none;
    margin: 0;
    padding: 0;
    display: flex;
    flex-direction: column;
    gap: 4px;
    max-height: 150px;
    overflow-y: auto;
  }

  .psms-observed-item {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 6px;
    padding: 4px 6px;
    border-radius: 4px;
    background: rgba(30, 41, 59, 0.75);
    border-left: 2px solid #f59e0b;
  }

  .psms-observed-meta {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 5px;
    color: #e2e8f0;

    b {
      font-size: 10.5px;
    }

    small {
      font-size: 10px;
      color: #94a3b8;
    }
  }

  .psms-observed-state {
    padding: 0 4px;
    border-radius: 3px;
    background: rgba(100, 116, 139, 0.35);
    color: #cbd5e1;
    font-size: 9.5px;

    &.live {
      background: rgba(14, 116, 144, 0.45);
      color: #bae6fd;
    }
  }
}

.psms-jump-disabled,
.psms-no-3d-hint {
  font-size: 9.5px;
  color: #64748b;
}
</style>
