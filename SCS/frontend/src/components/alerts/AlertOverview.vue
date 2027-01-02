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
      :aria-pressed="selected === card.key" :title="`点击筛选：${card.label}`" @click="$emit('select', card.key)">
      <span class="alert-metric__icon"><el-icon><component :is="card.icon" /></el-icon></span>
      <span class="alert-metric__body">
        <small>{{ card.label }}</small>
        <span class="alert-metric__bottom">
          <b>{{ card.value }}</b>
          <span class="alert-metric__hint" aria-hidden="true">{{ selected === card.key ? '已筛选' : '点击筛选' }}</span>
        </span>
      </span>
    </button>
  </div>
</template>

<style scoped>
.alert-metric { font: inherit; text-align: left; color: inherit; cursor: pointer; transition: border-color var(--app-transition), box-shadow var(--app-transition), transform var(--app-transition), background-color var(--app-transition); }
.alert-metric__body { flex: 1; min-width: 0; }
.alert-metric__body > small { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.alert-metric__bottom { display: flex; align-items: baseline; justify-content: space-between; gap: 6px; margin-top: 2px; }
.alert-metric__bottom b { margin-top: 0; font-variant-numeric: tabular-nums; }
.alert-metric__hint { flex: none; padding: 1px 6px; border-radius: 999px; font-size: 10.5px; font-weight: 600; color: var(--color-text-tertiary); background: var(--app-surface-secondary); border: 1px solid var(--color-divider); white-space: nowrap; transition: color var(--app-transition), background-color var(--app-transition), border-color var(--app-transition); }
.alert-metric:hover { border-color: var(--app-clickable-hover-border); box-shadow: var(--app-card-hover-shadow); transform: translateY(-1px); }
.alert-metric:hover .alert-metric__hint { color: var(--color-primary); background: var(--color-primary-soft); border-color: var(--app-clickable-hover-border); }
.alert-metric:active { transform: translateY(0); }
.alert-metric:focus-visible { outline: 2px solid var(--color-primary); outline-offset: 2px; }
.alert-metric[aria-pressed="true"] { border-color: var(--color-primary); box-shadow: inset 0 0 0 1px var(--color-primary), var(--app-card-hover-shadow); background: var(--color-primary-faint); }
.alert-metric[aria-pressed="true"] .alert-metric__hint { color: #fff; background: var(--color-primary); border-color: var(--color-primary); }
.alert-metric[data-tone="urgent"][aria-pressed="true"] { background: var(--color-danger-soft); border-color: var(--color-danger); box-shadow: inset 0 0 0 1px var(--color-danger), var(--app-card-hover-shadow); }
.alert-metric[data-tone="urgent"][aria-pressed="true"] .alert-metric__hint { background: var(--color-danger); border-color: var(--color-danger); }
</style>
