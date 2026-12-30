<script setup lang="ts">
import { computed } from 'vue'
import { Bell, Connection, Timer, User, Warning, WarningFilled } from '@element-plus/icons-vue'
import type { ScreenOverview } from '@/api/screen'

const props = defineProps<{ overview?: ScreenOverview | null }>()

const metrics = computed(() => {
  const ov = props.overview
  // 全部来自后端聚合；总览还没返回时显示「—」，不拿固定数字顶替
  const high = ov ? ov.urgentAlerts + ov.severeAlerts : 0
  const onlineRate = ov?.deviceTotal ? `${((ov.deviceOnline / ov.deviceTotal) * 100).toFixed(1)}%` : '—'
  const demo = (flag: boolean | undefined, text: string) => (flag ? `演示台账 · ${text}` : text)
  return [
    { key: 'staff', label: '在岗人员', value: ov ? String(ov.onDuty) : '—', unit: '人', sub: demo(ov?.onDutyDemo, '定位在线人数'), icon: User, tone: 'blue' },
    { key: 'device', label: '在线设备', value: ov ? `${ov.deviceOnline} / ${ov.deviceTotal}` : '—', unit: '台', sub: demo(ov?.deviceDemo, `在线率 ${onlineRate}`), icon: Connection, tone: 'green' },
    { key: 'alert', label: '今日告警', value: ov ? String(ov.todayAlerts) : '—', unit: '条', sub: '今日 0 点起统计', icon: Bell, tone: 'blue' },
    { key: 'handling', label: '处置中', value: ov ? String(ov.processingAlerts) : '—', unit: '起', sub: '含待复核', icon: Timer, tone: 'amber' },
    { key: 'high', label: '高风险事件', value: ov ? String(high) : '—', unit: '起', sub: high > 0 ? '未关闭的严重与紧急事件' : '暂无未关闭的高风险事件', icon: WarningFilled, tone: high > 0 ? 'red' : 'green' },
    { key: 'rate', label: '闭环率', value: ov?.closedRate != null ? String(ov.closedRate) : '—', unit: '%', sub: '已关闭 / 全部告警', icon: Warning, tone: 'blue' },
  ]
})
</script>

<template>
  <section class="bs-metrics">
    <div v-for="m in metrics" :key="m.key" class="bs-metric" :data-tone="m.tone">
      <div class="bs-metric__icon"><el-icon :size="20"><component :is="m.icon" /></el-icon></div>
      <div class="bs-metric__body">
        <span class="bs-metric__label">{{ m.label }}</span>
        <b>{{ m.value }}<i>{{ m.unit }}</i></b>
        <small>{{ m.sub }}</small>
      </div>
    </div>
  </section>
</template>
