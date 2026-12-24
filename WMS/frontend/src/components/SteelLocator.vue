<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { ApiError } from '@/api/http'
import { findBatchLocations, findLabelLocation, type BatchLocation, type LabelLocation } from '@/api/inventory'

const props = defineProps<{
  initialBatch?: string
  initialLabel?: string
}>()

const mode = ref<'batch' | 'label'>('batch')
const code = ref('')
const state = ref<'idle' | 'loading' | 'success' | 'error'>('idle')
const error = ref('')
const batches = ref<BatchLocation[]>([])
const labels = ref<LabelLocation[]>([])
const statusText: Record<LabelLocation['status'], string> = {
  IN_STOCK: '在库', PICKED: '已拣待发', SHIPPED: '已发运', VOID: '标签已作废', REVIEW: '待核对',
}
let pending: AbortController | undefined
let suppressModeReset = false

watch(mode, () => {
  if (suppressModeReset) return
  pending?.abort()
  code.value = ''
  state.value = 'idle'
  batches.value = []
  labels.value = []
})
watch(() => [props.initialBatch, props.initialLabel] as const, ([batch, label]) => {
  const b = (batch ?? '').trim()
  const l = (label ?? '').trim()
  if (b) {
    suppressModeReset = true
    mode.value = 'batch'
    code.value = b
    suppressModeReset = false
    void search()
  } else if (l) {
    suppressModeReset = true
    mode.value = 'label'
    code.value = l
    suppressModeReset = false
    void search()
  }
}, { immediate: true })
onBeforeUnmount(() => pending?.abort())

async function search() {
  const value = code.value.trim()
  if (!value) return
  pending?.abort()
  const controller = new AbortController()
  pending = controller
  state.value = 'loading'
  try {
    if (mode.value === 'batch') {
      const result = await findBatchLocations(value, controller.signal)
      if (!controller.signal.aborted) batches.value = result
    } else {
      const result = await findLabelLocation(value, controller.signal)
      if (!controller.signal.aborted) labels.value = result
    }
    if (!controller.signal.aborted) state.value = 'success'
  } catch (cause) {
    if (controller.signal.aborted) return
    error.value = cause instanceof ApiError ? cause.message : '钢材位置查询失败，请重试'
    state.value = 'error'
  }
}
</script>

<template>
  <section class="steel-locator" aria-label="钢材定位">
    <el-radio-group v-model="mode" aria-label="查询方式">
      <el-radio-button value="batch">按批次</el-radio-button>
      <el-radio-button value="label">按唯一标签</el-radio-button>
    </el-radio-group>
    <el-form class="lookup-form" @submit.prevent="search">
      <el-form-item :label="mode === 'batch' ? '批次号' : '唯一标签'">
        <el-input v-model="code" clearable :maxlength="mode === 'batch' ? 64 : 128"
          :aria-label="mode === 'batch' ? '批次号' : '唯一标签'"
          :placeholder="mode === 'batch' ? '输入完整批次号' : '扫描或输入标签编码'" />
      </el-form-item>
      <el-button type="primary" native-type="submit" :disabled="!code.trim()" :loading="state === 'loading'">查询</el-button>
    </el-form>
    <el-alert v-if="state === 'error'" type="error" :title="error" show-icon :closable="false" />
    <el-table v-if="state === 'success' && mode === 'batch'" :data="batches" empty-text="当前仓库和货主下没有该批次的在库库存">
      <el-table-column prop="batchCode" label="批次" min-width="150" />
      <el-table-column prop="goodCode" label="货品编码" min-width="115" />
      <el-table-column prop="goodName" label="货品名称" min-width="135" />
      <el-table-column prop="specification" label="规格" min-width="100" />
      <el-table-column prop="locationCode" label="当前库位" min-width="100" />
      <el-table-column label="在库数量" min-width="100">
        <template #default="{ row }">{{ row.quantity }} {{ row.unit }}</template>
      </el-table-column>
    </el-table>
    <el-table v-if="state === 'success' && mode === 'label'" :data="labels" empty-text="当前仓库和货主下未找到该标签">
      <el-table-column prop="serialCode" label="唯一标签" min-width="155" />
      <el-table-column label="批次" min-width="130"><template #default="{ row }">{{ row.batchCode || '待核对' }}</template></el-table-column>
      <el-table-column prop="goodCode" label="货品编码" min-width="115" />
      <el-table-column prop="goodName" label="货品名称" min-width="135" />
      <el-table-column prop="specification" label="规格" min-width="100" />
      <el-table-column label="数量" min-width="90"><template #default="{ row }">{{ row.quantity }} {{ row.unit }}</template></el-table-column>
      <el-table-column label="状态" min-width="100"><template #default="{ row }">{{ statusText[row.status as LabelLocation['status']] }}</template></el-table-column>
      <el-table-column label="当前库位" min-width="105"><template #default="{ row }">{{ row.locationCode || '—' }}</template></el-table-column>
      <el-table-column label="最后记录库位" min-width="120"><template #default="{ row }">{{ row.locationCode ? '—' : row.lastLocationCode }}</template></el-table-column>
    </el-table>
  </section>
</template>

<style scoped>
.steel-locator { padding: 16px; }
.lookup-form { display: flex; gap: 12px; flex-wrap: wrap; margin-top: 14px; }
.lookup-form .el-form-item { width: min(100%, 380px); }
</style>
