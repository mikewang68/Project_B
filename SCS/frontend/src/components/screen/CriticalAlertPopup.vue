<script setup lang="ts">
import { onBeforeUnmount, shallowRef, watch } from 'vue'
import { Aim, CircleCheck, WarningFilled } from '@element-plus/icons-vue'
import { linkageSummary, screenStatus } from '@/adapters/mobileAlert'
import type { MobileIncident } from '@/types/incident'
import { formatDuration } from '@/utils/eventTime'

const props = defineProps<{ incident: MobileIncident | null; showMap?: boolean }>()
const emit = defineEmits<{ acknowledge: []; locate: [incident: MobileIncident] }>()

const duration = shallowRef(0)
let timer: number | null = null

function clearDurationTimer(): void {
  if (timer !== null) {
    window.clearInterval(timer)
    timer = null
  }
}

function computeInitialDuration(incident: MobileIncident | null): number {
  if (!incident) return 0
  if (incident.occurredAt) {
    const occurredMs = Date.parse(incident.occurredAt)
    if (Number.isFinite(occurredMs)) {
      return Math.max(0, Math.floor((Date.now() - occurredMs) / 1000))
    }
  }
  return 0
}

watch(
  () => [props.incident?.id, props.incident?.occurredAt] as const,
  () => {
    clearDurationTimer()
    duration.value = computeInitialDuration(props.incident)
    if (props.incident) {
      timer = window.setInterval(() => {
        duration.value += 1
      }, 1000)
    }
  },
  { immediate: true },
)

onBeforeUnmount(() => {
  clearDurationTimer()
})
</script>

<template>
  <Transition name="bs-critical">
    <div v-if="props.incident" class="bs-critical" :class="{ 'is-viewing-map': showMap }">
      <div class="bs-critical__card">
        <header>
          <span class="bs-critical__tag"><el-icon :size="15"><WarningFilled /></el-icon>紧急安全事件</span>
          <span class="bs-critical__pulse"></span>
        </header>
        <h3>{{ props.incident.title }}</h3>
        <dl>
          <div><dt>人员 / 对象</dt><dd>{{ props.incident.target }}</dd></div>
          <div><dt>区域</dt><dd>{{ props.incident.area }}</dd></div>
          <div><dt>触发时间</dt><dd>{{ props.incident.time }}</dd></div>
          <div><dt>持续时间</dt><dd>{{ formatDuration(duration) }}</dd></div>
          <div><dt>当前状态</dt><dd :data-state="screenStatus(props.incident)">{{ screenStatus(props.incident) }}</dd></div>
          <div><dt>联动状态</dt><dd>{{ linkageSummary(props.incident.linkage) }}</dd></div>
        </dl>
        <footer>
          <button type="button" class="bs-critical__locate" @click="emit('locate', props.incident!)">
            <el-icon><Aim /></el-icon>查看位置
          </button>
          <button type="button" class="bs-critical__ack" @click="emit('acknowledge')">
            <el-icon><CircleCheck /></el-icon>确认已读
          </button>
        </footer>
        <p class="bs-critical__note">大屏端为只读展示，告警分派处置与规则配置请在管理端执行</p>
      </div>
    </div>
  </Transition>
</template>

<style scoped>
/* 定位后让出中间的地图和右侧事件列表，保留独立的确认已读操作。 */
.bs-critical.is-viewing-map { right: auto; left: 28px; top: auto; bottom: 28px; }
</style>
