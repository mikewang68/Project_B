<script setup lang="ts">
import { computed } from 'vue'
import { Files, QuestionFilled, Loading, Warning, AlarmClock, CircleCheck } from '@element-plus/icons-vue'
import type { AlertMetricKey, AlertMetrics } from '@/types/alert'

const props = defineProps<{ metrics: AlertMetrics; selected?: AlertMetricKey | undefined }>()
defineEmits<{ select: [key: AlertMetricKey] }>()

const cards = computed(() => [
  { key: 'total', tone: 'primary', icon: Files, label: '全部告警', value: props.metrics.total },
  { key: 'pending', tone: 'pending', icon: QuestionFilled, label: '待确认', value: props.metrics.pending },
  { key: 'active', tone: 'active', icon: Loading, label: '已确认未关闭', value: props.metrics.active },
  { key: 'severe', tone: 'severe', icon: Warning, label: '严重未关闭', value: props.metrics.severe },
  { key: 'urgent', tone: 'urgent', icon: AlarmClock, label: '紧急未关闭', value: props.metrics.urgent },
  { key: 'closed', tone: 'closed', icon: CircleCheck, label: '已关闭', value: props.metrics.closed },
] as const)
</script>

<template>
  <div class="alert-overview">
    <button v-for="card in cards" :key="card.key" type="button" class="alert-metric" :data-tone="card.tone"
      :aria-pressed="selected === card.key" :title="`只看：${card.label}`" @click="$emit('select', card.key)">
      <span class="alert-metric__icon"><el-icon><component :is="card.icon" /></el-icon></span>
      <span class="alert-metric__body"><small>{{ card.label }}</small><b>{{ card.value }}</b></span>
    </button>
  </div>
</template>

<style scoped>
.alert-metric { font: inherit; text-align: left; color: inherit; cursor: pointer; }
.alert-metric__body { min-width: 0; }
.alert-metric:hover { border-color: var(--app-clickable-hover-border); }
.alert-metric:focus-visible { outline: none; box-shadow: var(--app-focus-shadow); }
.alert-metric[aria-pressed="true"] { border-color: var(--color-primary); box-shadow: inset 0 0 0 1px var(--color-primary); }
</style>
