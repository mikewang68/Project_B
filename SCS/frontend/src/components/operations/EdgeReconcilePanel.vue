<script setup lang="ts">
import { onMounted, shallowRef } from 'vue'
import { ElMessage } from 'element-plus/es'
import { edgeReconcileApi, type EdgeReconcileBatch, type EdgeReconcileDemoScene } from '@/api/edgeReconcile'
import { ApiError } from '@/api/http'

const batches = shallowRef<EdgeReconcileBatch[]>([])
const sla = shallowRef<Record<string, number>>({})
const simulatorEnabled = shallowRef(false)
const loading = shallowRef(false)
const submitting = shallowRef(false)
const error = shallowRef('')

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    const data = await edgeReconcileApi.list(20)
    batches.value = data.list
    sla.value = data.sla
    simulatorEnabled.value = data.simulatorEnabled === true
  } catch (cause) {
    error.value = cause instanceof ApiError ? cause.message : '核验记录加载失败'
  } finally {
    loading.value = false
  }
}

/** 演示模拟入口：仅调用受后端 DemoFeatureGuard 保护的独立 /simulate 端点，不写入生产库与审计链。 */
async function simulate(scene: EdgeReconcileDemoScene): Promise<void> {
  if (!simulatorEnabled.value) return
  submitting.value = true
  error.value = ''
  try {
    const report = await edgeReconcileApi.simulate(scene)
    ElMessage.success(`演示批次 ${report.batchId} 已核验（仅演示态，不写入生产审计链）`)
    await load()
  } catch (cause) {
    error.value = cause instanceof ApiError ? cause.message : '演示批次提交失败'
  } finally {
    submitting.value = false
  }
}

function isSimulated(batch: EdgeReconcileBatch): boolean {
  return batch.simulated === true
}

function formatTime(iso: string | null | undefined): string {
  if (!iso) return '—'
  const date = new Date(iso)
  return Number.isNaN(date.getTime()) ? iso : date.toLocaleString('zh-CN', { hour12: false })
}

function digestStatusText(batch: EdgeReconcileBatch): string {
  if (batch.digestMatch === true) return 'SHA-256 一致'
  if (batch.digestMatch === false) return 'SHA-256 不一致'
  return '已计算摘要（未提供期望值）'
}

function digestStatusState(batch: EdgeReconcileBatch): 'true' | 'false' | 'neutral' {
  if (batch.digestMatch === true) return 'true'
  if (batch.digestMatch === false) return 'false'
  return 'neutral'
}

function durationText(ms: number): string {
  return ms >= 1000 ? `${(ms / 1000).toFixed(1)}s` : `${ms}ms`
}

onMounted(() => { void load() })
</script>

<template>
  <div class="dashboard-card ops-panel edge-reconcile">
    <div class="ops-card-head">
      <div><span>EDGE RECONCILE</span><h3>补传一致性核验</h3></div>
      <div class="edge-reconcile__head-actions">
        <small>接收侧幂等去重 · 时序校对 · SHA-256 一致性 · ≤5min SLA</small>
        <button type="button" class="edge-reconcile__btn is-ghost" :disabled="loading" @click="load">刷新</button>
      </div>
    </div>

    <!-- 演示模拟区：仅在后端 app.demo.simulator-enabled=true 时展示，数据与生产库完全隔离 -->
    <div v-if="simulatorEnabled" class="edge-reconcile__demo">
      <span class="edge-reconcile__demo-tag">演示模拟</span>
      <span class="edge-reconcile__demo-hint">以下按钮仅触发隔离演示场景（受 DemoFeatureGuard 保护，不写入生产库与审计链）</span>
      <div class="edge-reconcile__demo-actions">
        <button type="button" class="edge-reconcile__btn" :disabled="submitting" @click="simulate('normal')">正常补传</button>
        <button type="button" class="edge-reconcile__btn" :disabled="submitting" @click="simulate('duplicate')">含重复与乱序</button>
        <button type="button" class="edge-reconcile__btn" :disabled="submitting" @click="simulate('missing')">缺失与超时</button>
      </div>
    </div>

    <p v-if="error" class="edge-reconcile__error" role="alert">{{ error }}</p>

    <!-- SLA 汇总栅格 -->
    <dl class="edge-reconcile__sla">
      <div><dt>批次</dt><dd>{{ sla.batchCount ?? 0 }}</dd></div>
      <div><dt>达标</dt><dd class="is-ok">{{ sla.slaMetCount ?? 0 }}</dd></div>
      <div><dt>超时</dt><dd :class="{ 'is-bad': (sla.slaBreachedCount ?? 0) > 0 }">{{ sla.slaBreachedCount ?? 0 }}</dd></div>
      <div><dt>一致</dt><dd class="is-ok">{{ sla.consistentCount ?? 0 }}</dd></div>
      <div><dt>不一致</dt><dd :class="{ 'is-bad': (sla.inconsistentCount ?? 0) > 0 }">{{ sla.inconsistentCount ?? 0 }}</dd></div>
    </dl>

    <p v-if="!loading && batches.length === 0" class="edge-reconcile__empty">
      {{ simulatorEnabled
        ? '暂无补传核验记录；可点击上方「演示模拟」按钮触发隔离场景（真实补传批次由边缘网关提交后自动出现）。'
        : '暂无补传核验记录（真实补传批次由边缘网关提交后自动出现）。' }}
    </p>

    <ul v-else class="edge-reconcile__list">
      <li v-for="batch in batches" :key="batch.batchId" class="edge-reconcile__item">
        <div class="edge-reconcile__item-head">
          <strong class="edge-reconcile__batch">{{ batch.batchId }}</strong>
          <span v-if="isSimulated(batch)" class="edge-reconcile__tag">演示模拟</span>
          <span v-else class="edge-reconcile__tag edge-reconcile__tag--real">真实数据</span>
          <span class="edge-reconcile__badge" :data-ok="batch.consistent">
            {{ batch.consistent ? '核验一致' : '核验不一致' }}
          </span>
          <span class="edge-reconcile__badge" :data-ok="digestStatusState(batch)">
            {{ digestStatusText(batch) }}
          </span>
          <span class="edge-reconcile__badge" :data-ok="batch.slaMet">
            {{ batch.slaMet ? '≤5min 达标' : '超时' }} · {{ durationText(batch.replayDurationMs) }}
          </span>
        </div>

        <!-- 关键指标栅格：数字等宽对齐 -->
        <dl class="edge-reconcile__metrics">
          <div><dt>应收</dt><dd>{{ batch.expectedCount }}</dd></div>
          <div><dt>实收</dt><dd>{{ batch.receivedCount }}</dd></div>
          <div><dt>去重</dt><dd>{{ batch.duplicateCount }}</dd></div>
          <div><dt>乱序</dt><dd>{{ batch.outOfOrderCount }}</dd></div>
          <div><dt>缺失</dt><dd :class="{ 'is-bad': batch.missingCount > 0 }">{{ batch.missingCount }}</dd></div>
          <div><dt>拒绝</dt><dd :class="{ 'is-bad': batch.rejectedCount > 0 }">{{ batch.rejectedCount }}</dd></div>
        </dl>

        <div class="edge-reconcile__foot">
          <span class="edge-reconcile__time">{{ formatTime(batch.completedAt) }}</span>
          <span class="edge-reconcile__digest" :title="batch.payloadDigest">digest {{ batch.payloadDigest.slice(0, 16) }}…</span>
        </div>

        <p v-if="batch.missingRanges.length" class="edge-reconcile__missing">
          缺失号段：{{ batch.missingRanges.join('、') }}
        </p>
      </li>
    </ul>
  </div>
</template>

<style scoped>
.edge-reconcile { display: flex; flex-direction: column; gap: 10px; }
.edge-reconcile__head-actions { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }

/* ---- 演示模拟区 ---- */
.edge-reconcile__demo { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 12.5px; padding: 8px 10px; border: 1px dashed var(--app-clickable-hover-border); border-radius: var(--radius-button); background: var(--app-surface-secondary); }
.edge-reconcile__demo-tag { font-size: 11.5px; padding: 2px 8px; border-radius: 999px; background: var(--app-color-warning-light); color: var(--app-color-warning); white-space: nowrap; }
.edge-reconcile__demo-hint { color: var(--color-text-tertiary); font-size: 12px; }
.edge-reconcile__demo-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-left: auto; }
.edge-reconcile__btn { height: 28px; padding: 0 10px; border-radius: var(--radius-button); border: 1px solid var(--color-border); background: #fff; cursor: pointer; font-size: 12.5px; white-space: nowrap; transition: border-color var(--app-transition), color var(--app-transition); }
.edge-reconcile__btn:hover:not(:disabled) { border-color: var(--app-clickable-hover-border); color: var(--color-primary); }
.edge-reconcile__btn.is-ghost { background: var(--app-surface-secondary); }
.edge-reconcile__btn:disabled { opacity: .45; cursor: not-allowed; }

.edge-reconcile__error { margin: 0; padding: 8px 12px; border-radius: var(--radius-button); background: var(--color-danger-soft); color: var(--color-danger); font-size: 12.5px; }

/* ---- SLA 汇总栅格 ---- */
.edge-reconcile__sla { margin: 0; display: grid; grid-template-columns: repeat(auto-fit, minmax(72px, 1fr)); gap: 8px; }
.edge-reconcile__sla > div { display: flex; flex-direction: column; gap: 2px; min-width: 0; padding: 6px 8px; border: 1px solid var(--color-border); border-radius: var(--radius-button); background: var(--app-surface-secondary); }
.edge-reconcile__sla dt { font-size: 11.5px; color: var(--color-text-tertiary); }
.edge-reconcile__sla dd { margin: 0; font-size: 15px; font-weight: 650; font-variant-numeric: tabular-nums; color: var(--color-text); }

.edge-reconcile__empty { margin: 0; font-size: 12.5px; color: var(--color-text-tertiary); }

/* ---- 批次列表 ---- */
.edge-reconcile__list { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 8px; }
.edge-reconcile__item { border: 1px solid var(--color-border); border-radius: var(--radius-button); padding: 10px 12px; display: flex; flex-direction: column; gap: 8px; min-width: 0; }
.edge-reconcile__item-head { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 12.5px; }
.edge-reconcile__batch { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }
.edge-reconcile__tag { font-size: 11.5px; padding: 1px 7px; border-radius: 999px; background: var(--app-color-warning-light); color: var(--app-color-warning); white-space: nowrap; }
.edge-reconcile__tag--real { background: var(--app-color-success-light); color: var(--color-success); }
.edge-reconcile__badge { font-size: 11.5px; padding: 1px 7px; border-radius: 999px; background: var(--color-danger-soft); color: var(--color-danger); white-space: nowrap; }
.edge-reconcile__badge[data-ok='true'] { background: var(--app-color-success-light); color: var(--color-success); }
.edge-reconcile__badge[data-ok='neutral'] { background: var(--app-surface-secondary); color: var(--color-text-secondary); border: 1px solid var(--color-border); }

/* ---- 指标栅格 ---- */
.edge-reconcile__metrics { margin: 0; display: grid; grid-template-columns: repeat(auto-fit, minmax(60px, 1fr)); gap: 8px; }
.edge-reconcile__metrics > div { display: flex; flex-direction: column; gap: 2px; min-width: 0; }
.edge-reconcile__metrics dt { font-size: 11.5px; color: var(--color-text-tertiary); }
.edge-reconcile__metrics dd { margin: 0; font-size: 14px; font-weight: 650; font-variant-numeric: tabular-nums; color: var(--color-text); }

.is-ok { color: var(--color-success) !important; }
.is-bad { color: var(--color-danger) !important; }

.edge-reconcile__foot { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; }
.edge-reconcile__time { font-size: 12px; color: var(--color-text-secondary); font-variant-numeric: tabular-nums; white-space: nowrap; }
.edge-reconcile__digest { font-size: 11.5px; font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; color: var(--color-text-tertiary); overflow-wrap: anywhere; }
.edge-reconcile__missing { margin: 0; font-size: 12px; color: var(--app-color-warning); overflow-wrap: anywhere; }

@media (max-width: 640px) {
  .edge-reconcile__demo-actions { margin-left: 0; }
}
</style>
