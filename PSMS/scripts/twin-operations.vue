<script setup lang="ts">
import { ref, onMounted, onBeforeUnmount } from 'vue';
type Plan = { taskId: string; plannedQty: number; unit: string; route: string };
type Execution = {
  taskId: string;
  progress: number;
  node: string;
  status: string;
  blocked: boolean;
  waitReason: string;
  updatedAt: string;
  exceptionId?: string;
  device?: string;
  location: string;
  receivedQty?: number;
};
const plans = ref<Plan[]>([]);
const jobs = ref<Execution[]>([]);
const error = ref('');
const reference = ref(false);
const link = (id: string, exception?: string) =>
  'http://127.0.0.1:5182/process/' +
  (exception ? 'exceptions?exceptionId=' : 'records?taskId=') +
  encodeURIComponent(exception || id) +
  '&from=dts';
let timer: ReturnType<typeof setInterval>;
let loading = false;
const controller = new AbortController();
async function refresh() {
  if (loading) return;
  loading = true;
  try {
    const [a, b] = await Promise.all(
      ['plans', 'executions'].map(async (kind) => {
        const resp = await fetch('/api/v1/process/' + kind, {
          cache: 'no-store',
          signal: AbortSignal.any([controller.signal, AbortSignal.timeout(4000)]),
        });
        if (!resp.ok) throw Error();
        return resp.json();
      }),
    );
    if (a.revision !== b.revision) return;
    plans.value = a.data;
    jobs.value = b.data.sort(
      (x: Execution, y: Execution) =>
        Number(y.blocked) - Number(x.blocked) || y.updatedAt.localeCompare(x.updatedAt),
    );
    error.value = '';
  } catch {
    error.value = '工艺数据暂时不可用，正在重试';
  } finally {
    loading = false;
  }
}
onMounted(() => {
  refresh();
  timer = setInterval(refresh, 3000);
});
onBeforeUnmount(() => {
  clearInterval(timer);
  controller.abort();
});
</script>
<template>
  <div class="gy-live">
    <header>
      工艺作业进度 <button @click="reference = !reference">{{ reference ? '执行记录' : '计划参考' }}</button>
    </header>
    <div v-if="error">{{ error }}</div>
    <template v-else-if="reference"
      ><div v-for="p of plans" :key="p.taskId">
        {{ p.taskId }} · {{ p.route }} · {{ p.plannedQty }} {{ p.unit }}
      </div></template
    >
    <template v-else>
      <div v-if="!jobs.length">暂无已受理工单</div>
      <div v-for="t of jobs" :key="t.taskId" class="gy-task">
        <a :href="link(t.taskId)" target="_blank" rel="noopener noreferrer"
          >{{ t.taskId }} · {{ t.node }} · {{ t.progress }}%</a
        >
        <progress :value="t.progress" max="100" />
        <span>{{ t.status }} · {{ t.device || '设备待确认' }} · {{ t.location }}</span>
        <div v-if="t.waitReason">{{ t.waitReason }}</div>
        <a v-if="t.exceptionId" :href="link(t.taskId, t.exceptionId)" target="_blank" rel="noopener noreferrer"
          >查看异常 {{ t.exceptionId }}</a
        >
        <small>{{ new Date(t.updatedAt).toLocaleString('zh-CN') }}</small>
      </div>
    </template>
  </div>
</template>
<style scoped>
.gy-live {
  padding: 10px 12px;
  font-size: 12px;
  line-height: 1.55;
  max-height: 220px;
  overflow: auto;
  color: var(--text-primary);
  overflow-wrap: anywhere;
}
header {
  display: flex;
  justify-content: space-between;
  color: var(--highlight);
}
button,
a {
  color: #66cafc;
  background: none;
  border: 0;
  cursor: pointer;
}
progress,
small {
  display: block;
  width: 100%;
}
progress {
  height: 7px;
  accent-color: #39d699;
  margin: 4px 0;
}
small {
  color: var(--text-secondary);
}
.gy-task {
  margin-top: 9px;
}
</style>
