<script setup lang="ts">
import { computed, shallowRef } from 'vue'
import { resolveAreaCodes } from '@/adapters/siteAreaMatch'
import SiteZoneMiniMap, { type MiniMapZoneOverlay, type ZoneHeatTone } from '@/components/shared/SiteZoneMiniMap.vue'
import type { AreaRisk } from '@/types/analytics'

const props = defineProps<{ items: AreaRisk[]; activeArea: string | undefined }>()
const emit = defineEmits<{ drill: [value: string] }>()

const viewMode = shallowRef<'map' | 'list'>('map')
const maxTotal = computed(() => Math.max(...props.items.map((a) => a.total), 1))

interface ZoneBucket {
  code: string
  areaNames: string[]
  primaryArea: string
  total: number
  high: number
}

const zoneBuckets = computed(() => {
  const buckets = new Map<string, ZoneBucket>()
  for (const item of props.items) {
    const codes = resolveAreaCodes(item.area)
    if (!codes.length) continue
    for (const code of codes) {
      const existing = buckets.get(code)
      if (!existing) {
        buckets.set(code, {
          code,
          areaNames: [item.area],
          primaryArea: item.area,
          total: item.total,
          high: item.high,
        })
      } else {
        existing.areaNames.push(item.area)
        existing.total += item.total
        existing.high += item.high
      }
    }
  }
  return buckets
})

const mapZones = computed<MiniMapZoneOverlay[]>(() => {
  const list: MiniMapZoneOverlay[] = []
  for (const bucket of zoneBuckets.value.values()) {
    const ratio = bucket.total / maxTotal.value
    const tone: ZoneHeatTone = (bucket.high >= 2 || (bucket.high >= 1 && ratio >= 0.7))
      ? 'high'
      : (bucket.high >= 1 || ratio >= 0.45)
        ? 'mid'
        : 'low'
    const active = Boolean(props.activeArea && bucket.areaNames.includes(props.activeArea))
    list.push({
      code: bucket.code,
      tone,
      active,
      interactive: true,
      badge: `${bucket.total}起`,
      tooltip: `${bucket.areaNames.join(' / ')}：共 ${bucket.total} 起事件（高风险 ${bucket.high} 起），点击下钻`,
    })
  }
  return list
})

function handleZoneClick(code: string): void {
  const bucket = zoneBuckets.value.get(code)
  if (bucket) emit('drill', bucket.primaryArea)
}
</script>

<template>
  <div class="chart-card area-ranking" :data-active="!!activeArea">
    <header>
      <div>
        <span>HIGH-RISK AREAS</span>
        <h3>高风险区域</h3>
      </div>
      <div class="area-ranking__head-right">
        <div class="area-mode-switch" role="tablist" aria-label="区域视图切换">
          <button
            type="button"
            role="tab"
            :aria-selected="viewMode === 'map'"
            :class="{ active: viewMode === 'map' }"
            @click="viewMode = 'map'"
          >站场热力图</button>
          <button
            type="button"
            role="tab"
            :aria-selected="viewMode === 'list'"
            :class="{ active: viewMode === 'list' }"
            @click="viewMode = 'list'"
          >排行列表</button>
        </div>
      </div>
    </header>

    <div v-if="viewMode === 'map'" class="area-heatmap-panel">
      <SiteZoneMiniMap
        :zones="mapZones"
        compact
        @select-zone="handleZoneClick"
      />
      <div class="area-heatmap-legend">
        <span><i data-heat="low"></i>一般</span>
        <span><i data-heat="mid"></i>较高</span>
        <span><i data-heat="high"></i>高风险集中</span>
        <em>点击分区或下方标签下钻明细</em>
      </div>
      <div v-if="items.length" class="area-heatmap-chips">
        <button
          v-for="(item, index) in items"
          :key="item.area"
          type="button"
          class="area-heatmap-chip"
          :class="{ active: activeArea === item.area }"
          :data-high="item.high > 0"
          @click="emit('drill', item.area)"
        >
          <small>#{{ index + 1 }}</small>
          <b>{{ item.area }}</b>
          <span>{{ item.total }}起<em v-if="item.high > 0"> · 高风险{{ item.high }}</em></span>
        </button>
      </div>
      <p v-else class="area-heatmap-empty">当前筛选条件下暂无区域事件</p>
    </div>

    <ol v-else class="area-ranking__list">
      <li v-for="(item, index) in items" :key="item.area" :class="{ active: activeArea === item.area }" @click="emit('drill', item.area)">
        <span class="area-ranking__rank" :data-top="index < 2">{{ index + 1 }}</span>
        <div class="area-ranking__main">
          <div class="area-ranking__line">
            <b>{{ item.area }}</b>
            <span class="area-ranking__nums">事件 <em>{{ item.total }}</em><i>高风险 {{ item.high }}</i></span>
          </div>
          <div class="area-ranking__bar">
            <span class="area-ranking__bar-total" :style="{ width: (item.total / maxTotal * 100) + '%' }"></span>
            <span class="area-ranking__bar-high" :style="{ width: (item.total / maxTotal * item.high / item.total * 100) + '%' }"></span>
          </div>
        </div>
      </li>
    </ol>
  </div>
</template>
