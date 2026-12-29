<script setup lang="ts">
import type { CloudLink, HealthState, OpsInterface } from '@/types/operations'
import OpsHealthBadge from './OpsHealthBadge.vue'

const props = defineProps<{ list: OpsInterface[]; link: CloudLink }>()

function displayState(i: OpsInterface): HealthState {
  if (i.state === 'disabled') return 'disabled'
  if (props.link === 'disconnected' && i.cloudSide) return 'fault'
  return i.state
}

function latencyText(i: OpsInterface): string {
  if (i.state === 'disabled') return '—'
  if (props.link === 'disconnected' && i.cloudSide) return '不可达'
  return i.latencyMs === null ? '—' : `${i.latencyMs}ms`
}

function successRateText(i: OpsInterface): string {
  if (i.state === 'disabled' || i.successRate === null) return '—'
  return `${i.successRate.toFixed(2)}%`
}

function badgeLabel(i: OpsInterface): string {
  if (i.state === 'disabled') return '未启用'
  if (props.link === 'disconnected' && i.cloudSide) return '中断'
  if (i.state === 'degraded') return i.latencyMs !== null && i.latencyMs >= 120 ? '延迟' : '降级'
  if (i.state === 'fault') return '故障'
  return '正常'
}

function latencyTone(ms: number | null): string {
  if (ms !== null && ms >= 120) return 'text-warning'
  return ''
}
</script>

<template>
  <div class="dashboard-card ops-panel">
    <div class="ops-card-head">
      <div><span>KEY INTERFACES</span><h3>关键接口</h3></div>
      <small>延迟 / 成功率 / 错误次数</small>
    </div>
    <div class="if-list">
      <div
        v-for="i in list"
        :key="i.id"
        class="if-row"
        :data-fault="displayState(i) === 'fault'"
        :data-disabled="displayState(i) === 'disabled'"
      >
        <div class="if-row__main">
          <b>{{ i.name }}</b>
          <small class="mono">{{ i.id }}</small>
        </div>
        <div class="if-row__metrics">
          <span :class="latencyTone(i.latencyMs)">{{ latencyText(i) }}</span>
          <span>{{ successRateText(i) }}</span>
          <span>错误 {{ i.errorCount }}</span>
          <span>{{ i.lastCall }}</span>
        </div>
        <OpsHealthBadge :state="displayState(i)" :label="badgeLabel(i)" />
      </div>
    </div>
  </div>
</template>
