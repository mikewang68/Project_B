<script setup lang="ts">
import { onMounted, shallowRef } from 'vue'
import { useRoute } from 'vue-router'
import { interlockApi, type InterlockLine, type LineCode, type WorkOrderInspection as Inspection } from '@/api/interlocks'
import { ApiError } from '@/api/http'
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
    error.value = cause instanceof ApiError && cause.status === 404
      ? '当前后端未启用工单联锁工作台（需使用 psms-simulation 仿真配置启动后端）；其余 SCS 模块不受影响。'
      : cause instanceof Error ? cause.message : '本机联锁工作台不可用'
  }
})
</script>

<template>
  <section class="page-content workbench-page">
    <div class="dashboard-card workbench-controls">
      <nav class="workbench-cross-links" aria-label="关联模块">
        <RouterLink :to="{ path: '/fences', query: { fence: 'FENCE-REBAR-HANDOVER' } }">钢筋交接区电子围栏 ↗</RouterLink>
        <RouterLink to="/alarms">告警中心 ↗</RouterLink>
        <RouterLink to="/operations">运维监控 ↗</RouterLink>
        <RouterLink to="/rules">规则配置 ↗</RouterLink>
      </nav>
      <nav v-if="lines.length" aria-label="作业链">
        <el-button v-for="item in lines" :key="item.code" :type="line === item.code ? 'primary' : 'default'"
          :disabled="loading" @click="selectLine(item)">{{ item.code }} {{ item.title }}</el-button>
      </nav>
      <form @submit.prevent="load">
        <label>工单号 <input v-model="taskId" :disabled="loading" maxlength="128" placeholder="输入工单号" /></label>
        <label>仿真会话号 <input v-model="runId" :disabled="loading" placeholder="实时四链查询时填写" /></label>
        <el-button type="primary" native-type="submit" :loading="loading">查询工单</el-button>
      </form>
      <p v-if="error" class="workbench-notice" role="alert">{{ error }}</p>
    </div>
    <WorkOrderInspection v-if="work" :work="work" />
  </section>
</template>

<style scoped>
.workbench-controls { display: grid; gap: 14px; padding: 18px 20px; margin-bottom: 14px; }
.workbench-controls nav, .workbench-controls form, .workbench-controls label { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.workbench-controls label { font-size: 13px; font-weight: 600; color: var(--color-text-secondary); }
.workbench-controls input { max-width: 100%; min-height: 36px; border: 1px solid var(--color-border); border-radius: 9px; padding: 4px 10px; font-size: 13px; }
.workbench-controls p { margin: 0; }
.workbench-notice { padding: 10px 12px; border-radius: 10px; border: 1px solid #f5dab1; background: #fdf6ec; color: #9c6614; font-size: 13px; }
.workbench-cross-links a { padding: 6px 12px; border-radius: 9px; color: var(--color-primary); background: var(--color-primary-soft); font-size: 13px; font-weight: 650; text-decoration: none; }
.workbench-cross-links a:hover { background: #dceeff; }
</style>
