<script setup lang="ts">
import { onMounted, shallowRef } from 'vue'
import { useRoute } from 'vue-router'
import { interlockApi, type InterlockLine, type LineCode, type WorkOrderInspection as Inspection } from '@/api/interlocks'
import WorkOrderInspection from '@/components/interlock/WorkOrderInspection.vue'

const route = useRoute()
const lines = shallowRef<InterlockLine[]>([])
const line = shallowRef<LineCode>('G')
const taskId = shallowRef(typeof route.query.taskId === 'string' ? route.query.taskId : '')
const runId = shallowRef('')
const work = shallowRef<Inspection>()
const error = shallowRef('')
const loading = shallowRef(false)

async function load(): Promise<void> {
  if (loading.value) return
  loading.value = true
  error.value = ''
  work.value = undefined
  try {
    work.value = await interlockApi.workOrder(line.value, taskId.value, runId.value)
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '工单状态加载失败'
  } finally {
    loading.value = false
  }
}

function selectLine(next: InterlockLine): void {
  line.value = next.code
  work.value = undefined
  error.value = ''
  taskId.value = next.recordedTaskId
  runId.value = ''
  if (next.recordedTaskId) void load()
}

onMounted(async () => {
  try {
    lines.value = (await interlockApi.overview()).lines
    if (taskId.value) await load()
    else if (lines.value[0]?.recordedTaskId) selectLine(lines.value[0])
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '本机联锁工作台不可用'
  }
})
</script>

<template>
  <div class="page-view">
    <header class="page-head"><h1>工单联锁工作台</h1></header>
    <div class="dashboard-card workbench-controls">
      <nav aria-label="作业链">
        <el-button v-for="item in lines" :key="item.code" :type="line === item.code ? 'primary' : 'default'"
          :disabled="loading" @click="selectLine(item)">{{ item.code }} {{ item.title }}</el-button>
      </nav>
      <form @submit.prevent="load">
        <label>工单号 <input v-model="taskId" :disabled="loading" maxlength="128" /></label>
        <label>仿真会话号 <input v-model="runId" :disabled="loading" placeholder="实时四链查询时填写" /></label>
        <el-button native-type="submit" :loading="loading">查询工单</el-button>
      </form>
      <p v-if="error" role="alert">{{ error }}</p>
    </div>
    <WorkOrderInspection v-if="work" :work="work" />
  </div>
</template>

<style scoped>
.workbench-controls { display: grid; gap: 12px; padding: 16px; margin-bottom: 12px; }
.workbench-controls nav, .workbench-controls form, .workbench-controls label { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.workbench-controls input { max-width: 100%; min-height: 34px; border: 1px solid var(--color-border); border-radius: 6px; padding: 4px 8px; }
.workbench-controls p { margin: 0; }
</style>
