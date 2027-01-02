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
  if (props.controlFailure) return ['未收到停机状态', '设备侧状态回执超时，请现场确认']
  if (props.takeoverDone) return ['已登记现场确认', '现场人员确认设备已停止']
  if (!props.hasPair) return ['暂无设备对', '请选择已配置配对的设备']
  if (props.risk === '待确认') return ['风险待确认', props.loading ? '正在查询设备对回执' : '当前距离或风险状态不可用']
  if (props.pair?.mitigationCode === 'HEIGHT_CLEAR') {
    const clearance = props.pair.verticalClearance?.toFixed(1)
    return ['高空错层 · 无碰撞风险', clearance ? `垂直净空 ${clearance}m 大于安全余量，立体通行安全` : '吊具高度处于安全净空上方']
  }
  if (props.pair?.mitigationCode === 'PARALLEL_PASS') {
    const offset = props.pair.lateralOffset?.toFixed(1)
    return ['平行错车 · 无碰撞风险', offset ? `横向偏距 ${offset}m，不在同一冲突通道` : '两设备处于平行通道无交叉']
  }
  if (props.pair?.mitigationCode === 'RECEDING') {
    return ['设备正在远离', '相对间距扩大中，持续监测']
  }
  if (props.risk === '紧急') return props.deviceStopped ? ['设备已停止', '已收到设备侧上报的停机状态'] : ['紧急碰撞风险', '建议现场立即停止设备运行']
  if (props.risk === '严重') return ['严重碰撞风险', props.pair?.pairId ? '请检查声光示警回执及设备间距' : '建议减速避让，请现场通知司机']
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
  return speed === undefined ? '待确认' : `${Math.abs(speed).toFixed(1)} m/s`
})

const radarQuality = computed(() => {
  if (props.pair?.radarDown) return '数据中断'
  const quality = props.pair?.radarQuality
  return quality === undefined ? '待确认' : quality + '%'
})

interface FactorBadge {
  label: string
  value: string
  tone: 'safe' | 'info' | 'warn'
  title?: string
}

const multiFactors = computed<FactorBadge[]>(() => {
  const p = props.pair
  if (!p || p.radarDown) return []
  const items: FactorBadge[] = []
  const parallel = p.collinear === false || p.mitigationCode === 'PARALLEL_PASS' || (p.lateralOffset !== undefined && p.lateralOffset > 2.5)
  const clear = p.mitigationCode === 'HEIGHT_CLEAR' || (p.verticalClearance !== undefined && p.verticalClearance > 1.5)
  const spatialClear = parallel || clear
  if (p.lateralOffset !== undefined || p.collinear !== undefined) {
    items.push({
      label: '轨迹关系',
      value: parallel
        ? `平行错车${p.lateralOffset !== undefined ? ` · 偏距 ${p.lateralOffset.toFixed(1)}m` : ''}`
        : `共线通道${p.lateralOffset !== undefined ? ` · 偏距 ${p.lateralOffset.toFixed(1)}m` : ''}`,
      tone: parallel ? 'info' : 'warn',
    })
  }
  if (p.verticalClearance !== undefined || p.hookHeight !== undefined) {
    items.push({
      label: '高度净空',
      value: clear
        ? `高空错层 · 净空 ${(p.verticalClearance ?? 0).toFixed(1)}m`
        : p.hookHeight !== undefined
          ? `吊具 ${p.hookHeight.toFixed(1)}m / 车高 ${(p.vehicleHeight ?? 3.8).toFixed(1)}m`
          : `同平面 · 净空 ${(p.verticalClearance ?? 0).toFixed(1)}m`,
      tone: clear ? 'info' : 'warn',
    })
  }
  if (p.direction || p.ttcSeconds !== undefined) {
    const receding = p.mitigationCode === 'RECEDING' || p.direction === '远离'
    const hasTtc = !receding && p.ttcSeconds !== undefined && !p.mitigationCode && !spatialClear
    items.push({
      label: '运动趋势',
      value: receding
        ? '远离安全'
        : hasTtc && p.ttcSeconds !== undefined
          ? `${p.direction ?? '接近'} · 预计碰撞 ${p.ttcSeconds.toFixed(1)}s (TTC)`
          : p.direction ?? '实时监测',
      tone: receding ? 'safe' : (p.mitigationCode || spatialClear) ? 'info' : 'warn',
      ...(hasTtc ? { title: 'TTC（预计碰撞时间）：按当前相对速度持续接近时预计接触的剩余秒数，越小越危险' } : {}),
    })
  }
  return items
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
    <div v-if="multiFactors.length" class="risk-factors" aria-label="多维联合判定因子">
      <div v-for="item in multiFactors" :key="item.label" class="risk-factor-chip" :data-tone="item.tone" :title="item.title">
        <small>{{ item.label }}</small>
        <b>{{ item.value }}</b>
      </div>
    </div>
    <dl class="risk-metric-grid">
      <div><dt>相对速度</dt><dd>{{ relativeSpeed }}</dd></div>
      <div><dt>雷达质量</dt><dd>{{ radarQuality }}</dd></div>
      <div class="risk-receipt-time"><dt>回执时间</dt><dd><time v-if="receiptTime" :datetime="pair?.ts">{{ receiptTime }}</time><span v-else>待确认</span></dd></div>
    </dl>
    <template v-if="pair && !pair.pairId">
      <div class="plc-state" :data-state="controlFailure ? 'failed' : deviceStopped ? 'success' : 'normal'"><span><i></i>设备侧回执（只读）</span><b>{{ plcStatus }}</b></div>
      <div v-if="controlFailure" class="takeover-alert"><b>设备状态：未确认</b><p>没有收到设备侧回执，必须由现场人员确认设备已停止。</p><button v-permission="'safety:module:collision:execute'" type="button" @click="$emit('takeover')">登记现场确认</button></div>
      <button v-if="deviceStopped && !controlFailure" type="button" class="risk-release-button" @click="$emit('release')">解除风险</button>
    </template>
  </aside>
</template>
