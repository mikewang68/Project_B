<script setup lang="ts">
import { computed } from 'vue'
import { CAD_ZONES, resolveAreaCodes } from '@/adapters/siteAreaMatch'
import RiskBadge from '@/components/shared/RiskBadge.vue'
import SiteZoneMiniMap, { type MiniMapZoneOverlay } from '@/components/shared/SiteZoneMiniMap.vue'
import type { SafetyRule } from '@/types/rule'

const props = defineProps<{ rule: SafetyRule }>()

const isAllSite = computed(() =>
  !props.rule.areas.length || props.rule.areas.some((a) => a.includes('全部') || a.includes('全厂')),
)

const matchedZoneCodes = computed(() => {
  if (isAllSite.value) return CAD_ZONES.map((z) => z.code)
  const set = new Set<string>()
  for (const area of props.rule.areas) {
    for (const code of resolveAreaCodes(area)) set.add(code)
  }
  return [...set]
})

const mapZones = computed<MiniMapZoneOverlay[]>(() => {
  const tone = props.rule.risk === '紧急' || props.rule.risk === '严重'
    ? 'high'
    : props.rule.risk === '预警'
      ? 'mid'
      : 'focus'
  return matchedZoneCodes.value.map((code) => ({
    code,
    tone: isAllSite.value ? 'focus' : tone,
    tooltip: `${props.rule.name} · 生效范围`,
  }))
})

const conditionSummary = computed(() => {
  if (props.rule.params.length) {
    return props.rule.params.slice(0, 3).map((p) => `${p.label}：${p.value}`)
  }
  switch (props.rule.category) {
    case '人员安全': return ['人员进入生效围栏或隔离带']
    case '设备安全': return ['设备相对间距低于安全阈值']
    case 'AI识别': return ['视觉模型识别违规并达置信度']
    case '联动策略': return ['高风险事件触发联锁/联动策略']
    case '通知策略': return ['事件达到对应等级触发分级通知']
    default: return ['满足当前规则判定条件']
  }
})

interface MetricTick {
  label: string
  value: number
  unit: string
  percent: number
  danger: boolean
}

const distanceTicks = computed<MetricTick[]>(() => {
  const ticks: MetricTick[] = []
  for (const p of props.rule.params) {
    const m = /(\d+(?:\.\d+)?)\s*(?:m|米)/i.exec(p.value)
    if (!m) continue
    const val = Number(m[1])
    if (Number.isFinite(val) && val > 0 && val <= 30) {
      ticks.push({ label: p.label, value: val, unit: 'm', percent: 0, danger: Boolean(p.danger) })
    }
  }
  if (!ticks.length) return []
  const maxVal = Math.max(15, ...ticks.map((t) => t.value * 1.25))
  return ticks
    .sort((a, b) => a.value - b.value)
    .map((t) => ({ ...t, percent: Math.min(94, Math.max(6, (t.value / maxVal) * 100)) }))
})

const percentGauge = computed<{ label: string; value: number } | null>(() => {
  if (distanceTicks.value.length) return null
  for (const p of props.rule.params) {
    const m = /(\d+(?:\.\d+)?)\s*%/.exec(p.value)
    if (!m) continue
    const val = Number(m[1])
    if (Number.isFinite(val) && val >= 0 && val <= 100) {
      return { label: p.label, value: val }
    }
  }
  return null
})
</script>

<template>
  <section class="rule-visual-summary" aria-label="规则可视化图谱">
    <div class="rule-visual-block">
      <div class="rule-visual-head">
        <h4>触发逻辑图谱</h4>
        <small>{{ rule.category }} · {{ rule.version }}</small>
      </div>

      <div class="rule-flow-track">
        <div class="rule-flow-node rule-flow-node--cond">
          <small>① 触发条件</small>
          <ul>
            <li v-for="text in conditionSummary" :key="text">{{ text }}</li>
          </ul>
        </div>
        <span class="rule-flow-arrow" aria-hidden="true">→</span>
        <div class="rule-flow-node rule-flow-node--risk">
          <small>② 风险定级</small>
          <div class="rule-flow-risk-wrap">
            <RiskBadge :risk="rule.risk" />
            <em v-if="rule.highRisk">高危参数</em>
          </div>
        </div>
        <span class="rule-flow-arrow" aria-hidden="true">→</span>
        <div class="rule-flow-node rule-flow-node--act">
          <small>③ 联动处置</small>
          <div v-if="rule.actions.length" class="rule-flow-actions">
            <span v-for="act in rule.actions.slice(0, 4)" :key="act">{{ act }}</span>
          </div>
          <p v-else>生成告警并进入待确认流程</p>
        </div>
      </div>

      <div v-if="distanceTicks.length" class="rule-threshold-gauge">
        <div class="rule-threshold-gauge__head">
          <span>距离阈值标尺</span>
          <small>越小风险越高</small>
        </div>
        <div class="rule-threshold-bar">
          <i class="zone-danger"></i>
          <i class="zone-warning"></i>
          <i class="zone-safe"></i>
          <span
            v-for="tick in distanceTicks"
            :key="tick.label"
            class="rule-threshold-tick"
            :class="{ 'is-danger': tick.danger }"
            :style="{ left: `${tick.percent}%` }"
            :title="`${tick.label}：${tick.value}${tick.unit}`"
          >
            <b>{{ tick.value }}{{ tick.unit }}</b>
          </span>
        </div>
      </div>

      <div v-else-if="percentGauge" class="rule-percent-gauge">
        <div class="rule-threshold-gauge__head">
          <span>{{ percentGauge.label }}</span>
          <b>{{ percentGauge.value }}%</b>
        </div>
        <div class="rule-percent-track">
          <span :style="{ width: `${percentGauge.value}%` }"></span>
        </div>
      </div>
    </div>

    <div class="rule-visual-block">
      <div class="rule-visual-head">
        <h4>生效范围 CAD 示意</h4>
        <small>{{ isAllSite ? '全厂通用范围' : rule.areas.join('、') }}</small>
      </div>
      <SiteZoneMiniMap :zones="mapZones" :show-zone-labels="!isAllSite" compact />
    </div>
  </section>
</template>

<style scoped>
.rule-visual-summary {
  display: flex;
  flex-direction: column;
  gap: 12px;
  margin-bottom: 14px;
}

.rule-visual-block {
  padding: 12px 13px;
  border: 1px solid #e4ecf4;
  border-radius: 13px;
  background: #f9fbfd;
}

.rule-visual-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 9px;
}

.rule-visual-head h4 {
  margin: 0;
  font-size: 13px;
  font-weight: 700;
  color: var(--color-text);
}

.rule-visual-head small {
  color: var(--color-text-tertiary);
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.rule-flow-track {
  display: grid;
  grid-template-columns: minmax(0, 1.3fr) auto minmax(0, .75fr) auto minmax(0, 1.15fr);
  align-items: center;
  gap: 6px;
}

.rule-flow-node {
  min-height: 68px;
  padding: 8px 10px;
  border: 1px solid #dce6f0;
  border-radius: 10px;
  background: #fff;
}

.rule-flow-node > small {
  display: block;
  margin-bottom: 5px;
  color: var(--color-primary);
  font-size: 12px;
  font-weight: 700;
}

.rule-flow-node ul {
  margin: 0;
  padding-left: 14px;
  font-size: 13px;
  line-height: 1.45;
  color: var(--color-text-secondary);
}

.rule-flow-node p {
  margin: 0;
  font-size: 13px;
  color: var(--color-text-tertiary);
}

.rule-flow-risk-wrap {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
}

.rule-flow-risk-wrap em {
  padding: 1px 6px;
  border-radius: 5px;
  background: var(--color-danger-soft);
  color: var(--color-danger);
  font-style: normal;
  font-size: 12px;
  font-weight: 700;
}

.rule-flow-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.rule-flow-actions span {
  padding: 2px 6px;
  border-radius: 6px;
  background: var(--color-primary-soft);
  color: var(--color-primary);
  font-size: 12px;
  font-weight: 650;
}

.rule-flow-arrow {
  color: #9bb4cd;
  font-size: 13px;
  font-weight: 700;
}

.rule-threshold-gauge,
.rule-percent-gauge {
  margin-top: 10px;
  padding-top: 9px;
  border-top: 1px dashed #dce6f0;
}

.rule-threshold-gauge__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 16px;
  font-size: 12px;
  color: var(--color-text-secondary);
}

.rule-threshold-gauge__head small {
  color: var(--color-text-tertiary);
}

.rule-threshold-bar {
  position: relative;
  height: 7px;
  display: flex;
  border-radius: 999px;
  background: #ebeef5;
}

.rule-threshold-bar .zone-danger { width: 28%; border-radius: 999px 0 0 999px; background: #fbc4c4; }
.rule-threshold-bar .zone-warning { width: 32%; background: #f5dab1; }
.rule-threshold-bar .zone-safe { flex: 1; border-radius: 0 999px 999px 0; background: #c2e7b0; }

.rule-threshold-tick {
  position: absolute;
  top: 50%;
  width: 9px;
  height: 9px;
  border: 2px solid #fff;
  border-radius: 50%;
  background: var(--color-primary);
  box-shadow: 0 2px 5px rgb(31 45 61 / 25%);
  transform: translate(-50%, -50%);
}

.rule-threshold-tick.is-danger {
  background: var(--color-danger);
}

.rule-threshold-tick b {
  position: absolute;
  bottom: 10px;
  left: 50%;
  transform: translateX(-50%);
  padding: 1px 5px;
  border-radius: 4px;
  background: #1f2d3d;
  color: #fff;
  font-size: 12px;
  white-space: nowrap;
}

.rule-percent-gauge .rule-threshold-gauge__head {
  margin-bottom: 6px;
}

.rule-percent-track {
  height: 7px;
  border-radius: 999px;
  background: #e4ecf4;
  overflow: hidden;
}

.rule-percent-track span {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: linear-gradient(90deg, #409eff, #67c23a);
}
</style>
