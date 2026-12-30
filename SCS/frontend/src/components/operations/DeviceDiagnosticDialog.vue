<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElDialog } from 'element-plus/es'
import type { HealthState, OpsDevice } from '@/types/operations'
import { operationsApi, type BackendEdgeNode } from '@/api/operations'
import { toOpsDevice } from '@/adapters/operations'
import { createLatestGuard } from '@/composables/useLatestGuard'
import { formatEventTime, formatEventTimeAgo } from '@/utils/eventTime'
import OpsHealthBadge from './OpsHealthBadge.vue'

const props = defineProps<{ modelValue: boolean; device: OpsDevice | null; simulatorEnabled?: boolean }>()
const emit = defineEmits<{
  'update:modelValue': [v: boolean]
  reconnect: [device: OpsDevice]
}>()

/** 一次读取的结果；nodes 为 null 表示节点台账没读到（设备本身仍可展示）。 */
interface Reading { device: OpsDevice; nodes: BackendEdgeNode[] | null; at: Date }

const reading = ref(false)
const error = ref('')
const result = ref<Reading | null>(null)
const guard = createLatestGuard()

const shown = computed(() => result.value?.device ?? props.device)
const isCamera = computed(() => shown.value?.kind === '摄像头' || /^CAM-\d+$/.test(shown.value?.id ?? ''))
/** 后端对没有关联边缘节点的设备返回占位值 PLATFORM。 */
const edgeId = computed(() => (shown.value?.edgeId === 'PLATFORM' ? '' : shown.value?.edgeId ?? ''))

const facts = computed<{ label: string; text: string; state?: HealthState }[]>(() => {
  if (!result.value) return []
  const { device, at } = result.value
  return [
    { label: '设备状态', state: device.state, text: device.issue },
    { label: '最近更新', text: formatEventTimeAgo(device.lastSeen, '未上报', at) },
    ...(typeof device.latencyMs === 'number' ? [{ label: '通信延迟', text: `${device.latencyMs}ms` }] : []),
    { label: '边缘节点', text: edgeText(result.value) },
  ]
})

function edgeText({ nodes }: Reading): string {
  if (!edgeId.value) return '未关联边缘节点'
  if (!nodes) return `${edgeId.value} · 连接状态读取失败`
  const node = nodes.find((n) => n.id === edgeId.value)
  if (!node) return `${edgeId.value} · 节点台账中没有记录`
  return `${node.id} · 云端连接${node.cloudConnected && node.status !== 'OFFLINE' ? '正常' : '中断'}`
}

/** 重新读取后端台账中的当前状态；读不到就如实报错，不沿用页面上的旧状态。 */
async function read(): Promise<void> {
  const id = props.device?.id
  if (!id) return
  const token = guard.next()
  reading.value = true
  error.value = ''
  result.value = null
  const [devices, nodes] = await Promise.allSettled([operationsApi.devices(), operationsApi.edgeNodes()])
  if (!guard.isLatest(token)) return
  reading.value = false
  if (devices.status === 'rejected') {
    error.value = `读取设备状态失败：${devices.reason instanceof Error ? devices.reason.message : '请稍后重试'}`
    return
  }
  const found = devices.value.list.find((d) => d.id === id)
  if (!found) {
    error.value = '设备台账中没有该设备，可能已移除或不在当前授权范围'
    return
  }
  result.value = { device: toOpsDevice(found), nodes: nodes.status === 'fulfilled' ? nodes.value.list : null, at: new Date() }
}

watch(
  () => (props.modelValue ? props.device?.id : undefined),
  (id) => {
    if (id) void read()
    else guard.next() // 关闭后丢弃仍在途的响应
  },
  { immediate: true },
)

function reconnect(): void {
  if (shown.value) emit('reconnect', shown.value)
  emit('update:modelValue', false)
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    class="device-diag-dialog"
    width="480px"
    :close-on-click-modal="false"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <template #header>
      <div class="ops-dialog-heading">
        <span>DEVICE DIAGNOSTIC</span>
        <h2>{{ device?.id }} 设备诊断</h2>
      </div>
    </template>
    <div v-if="shown" class="diag-body" :aria-busy="reading">
      <div class="diag-meta">
        <div><small>设备名称</small><b>{{ shown.name }}</b></div>
        <div><small>设备类型</small><b>{{ shown.kind }}</b></div>
        <div><small>所在区域</small><b>{{ shown.area || '未登记' }}</b></div>
        <div><small>挂载节点</small><b :class="{ mono: edgeId }">{{ edgeId || '未关联' }}</b></div>
      </div>
      <p v-if="error" class="diag-error" role="alert">{{ error }}</p>
      <template v-else-if="result">
        <dl class="diag-facts">
          <div v-for="fact in facts" :key="fact.label">
            <dt>{{ fact.label }}</dt>
            <dd><OpsHealthBadge v-if="fact.state" :state="fact.state" />{{ fact.text }}</dd>
          </div>
        </dl>
        <p class="diag-note">读取于 {{ formatEventTime(result.at.toISOString()) }}。以上为设备台账记录的状态，系统只读监视，不会对设备发起检测。</p>
      </template>
      <p v-else class="diag-note">正在读取设备状态…</p>
      <div class="diag-cross-links">
        <RouterLink v-if="isCamera" :to="{ path: '/ai', query: { camera: shown.id } }">查看该摄像头 AI 事件 →</RouterLink>
        <RouterLink :to="{ path: '/alarms', query: { keyword: shown.id } }">查看相关告警 →</RouterLink>
      </div>
    </div>
    <template #footer>
      <button type="button" class="ops-btn" @click="emit('update:modelValue', false)">关闭</button>
      <button type="button" class="ops-btn" :disabled="reading" @click="read">{{ reading ? '读取中…' : '重新读取' }}</button>
      <button v-if="simulatorEnabled" v-permission="'safety:module:ops:execute'" type="button" class="ops-btn primary" :disabled="!result" @click="reconnect">重新连接设备</button>
    </template>
  </el-dialog>
</template>
