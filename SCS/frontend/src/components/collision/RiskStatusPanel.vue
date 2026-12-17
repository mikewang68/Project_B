<script setup lang="ts">
import { computed } from 'vue'
import { CircleCheckFilled, WarningFilled } from '@element-plus/icons-vue'
import RiskBadge from '@/components/shared/RiskBadge.vue'
import type { CollisionPair, CollisionRisk } from '@/types/collision'

const props = defineProps<{
  risk: CollisionRisk
  distance: number | undefined
  pair: CollisionPair | undefined
  loading: boolean
  hasPair: boolean
  deviceStopped: boolean
  plcStatus: string
  controlFailure: boolean
  takeoverDone: boolean
}>()
defineEmits<{ refresh: []; takeover: []; release: [] }>()

const message = computed(() => {
  if (props.pair?.radarDown) return ['雷达数据中断', '无法确认安全距离，建议限制设备运行']
  if (props.controlFailure) return ['未确认设备已停机', 'PLC 回执超时，请立即人工接管']
  if (props.takeoverDone) return ['人工接管完成', '现场已确认设备停止']
  if (!props.hasPair) return ['暂无设备对', '请选择已配置配对的设备']
  if (props.risk === '待确认') return ['风险待确认', props.loading ? '正在查询设备对回执' : '当前距离或风险状态不可用']
  if (props.risk === '紧急') return props.deviceStopped ? ['风险控制成功', 'PLC 已确认设备停止'] : ['紧急碰撞风险', '系统建议立即停止设备运行']
  if (props.risk === '严重') return ['严重碰撞风险', props.pair?.pairId ? '请检查声光示警回执及设备间距' : '请关注减速请求回执']
  if (props.risk === '预警') return ['设备距离进入预警范围', '建议减速并持续关注运行趋势']
  return ['当前风险安全', '设备间距充足']
})

const receiptTime = computed(() => {
  const timestamp = props.pair?.ts
  if (!timestamp) return undefined
  const date = new Date(timestamp)
  return Number.isNaN(date.getTime()) ? undefined : date.toLocaleString('zh-CN', { hour12: false })
})

const relativeSpeed = computed(() => {
  if (props.pair?.radarDown) return '数据中断'
  const speed = props.pair?.relSpeed
  return speed === undefined ? '待确认' : speed.toFixed(1) + ' m/s'
})

const radarQuality = computed(() => {
  if (props.pair?.radarDown) return '数据中断'
  const quality = props.pair?.radarQuality
  return quality === undefined ? '待确认' : quality + '%'
})
</script>

<template>
  <aside class="dashboard-card risk-status-panel" :data-risk="risk">
    <header>
      <h2>实时风险状态</h2>
      <div class="risk-panel-actions">
        <RiskBadge :risk="risk" />
        <button v-if="hasPair" type="button" :disabled="loading" @click="$emit('refresh')">刷新回执</button>
      </div>
    </header>
    <section class="risk-hero">
      <div class="risk-hero__icon"><el-icon><CircleCheckFilled v-if="risk === '安全'" /><WarningFilled v-else /></el-icon></div>
      <small>当前设备间距</small>
      <strong>{{ distance?.toFixed(1) ?? '—' }}<em v-if="distance !== undefined">m</em></strong>
      <h3>{{ message[0] }}</h3><p>{{ message[1] }}</p>
    </section>
    <dl class="risk-metric-grid">
      <div><dt>相对速度</dt><dd>{{ relativeSpeed }}</dd></div>
      <div><dt>雷达质量</dt><dd>{{ radarQuality }}</dd></div>
      <div class="risk-receipt-time"><dt>回执时间</dt><dd><time v-if="receiptTime" :datetime="pair?.ts">{{ receiptTime }}</time><span v-else>待确认</span></dd></div>
    </dl>
    <template v-if="pair && !pair.pairId">
      <div class="plc-state" :data-state="controlFailure ? 'failed' : deviceStopped ? 'success' : 'normal'"><span><i></i>PLC 控制状态</span><b>{{ plcStatus }}</b></div>
      <div v-if="controlFailure" class="takeover-alert"><b>设备状态：未确认</b><p>控制链路未闭环，必须由现场人员确认设备已停止。</p><button v-permission="'safety:module:collision:execute'" type="button" @click="$emit('takeover')">人工接管</button></div>
      <button v-if="deviceStopped && !controlFailure" type="button" class="risk-release-button" @click="$emit('release')">解除风险</button>
    </template>
  </aside>
</template>
