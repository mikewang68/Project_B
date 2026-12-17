<script setup lang="ts">
import { computed, useId } from 'vue'
import { metresToPlan, toPlanView } from '@/adapters/sitePlan'
import type { FencePoint, FenceTone } from '@/types/fence'

/**
 * 一个围栏在地图上的图形：核心区、外围隔离带和顶点。名称由 SafetyMapCanvas 另外写（见 fenceMapLabel.ts）。
 * points 是接口口径的百分比坐标，这里换成等比视图坐标再画。
 */
const props = withDefaults(defineProps<{
  points: FencePoint[]
  /** 外围逻辑缓冲区（隔离带）距离，米。 */
  bufferDistance?: number | undefined
  /** 等比视图的高度，见 adapters/sitePlan.ts。 */
  viewHeight?: number
  tone: FenceTone
  selected?: boolean
  preview?: boolean
}>(), { bufferDistance: undefined, viewHeight: 100, selected: false, preview: false })

const maskId = useId()

const vertices = computed(() => props.points.map((point) => toPlanView(point.x, point.y, props.viewHeight)))
const polygonPoints = computed(() => vertices.value.map(([x, y]) => `${x},${y}`).join(' '))
const ringPath = computed(() => `M${polygonPoints.value}Z`)

/**
 * 隔离带不另算外扩多边形：把围栏轮廓按两倍缓冲距离描边，再用遮罩挖掉围栏内部，
 * 得到的就是一圈等宽的隔离带，圆角也和真实的外扩一致。
 */
const bufferWidth = computed(() => (props.bufferDistance ?? 0) > 0 && vertices.value.length >= 3
  ? metresToPlan(props.bufferDistance ?? 0) * 2
  : 0)
</script>

<template>
  <g class="fence-polygon" :data-tone="tone" :class="{ 'is-selected': selected, 'is-preview': preview }">
    <!-- 外围逻辑缓冲区（隔离带预警区，不要等真到红线才报警） -->
    <template v-if="bufferWidth > 0">
      <mask :id="maskId" class="fence-buffer-mask" maskUnits="userSpaceOnUse" x="-20" y="-20" width="160" height="140">
        <rect x="-20" y="-20" width="160" height="140" fill="#fff" />
        <path :d="ringPath" fill="#000" />
      </mask>
      <path
        class="fence-buffer-zone"
        :d="ringPath"
        :style="{ strokeWidth: `${bufferWidth}px` }"
        :mask="`url(#${maskId})`"
      />
    </template>
    <!-- 物理/电子围栏核心红线区域 -->
    <polygon v-if="vertices.length >= 3" :points="polygonPoints" />
    <polyline v-else-if="vertices.length > 1" :points="polygonPoints" />
    <circle v-for="(point, index) in (preview ? vertices : [])" :key="index" class="fence-vertex" :cx="point[0]" :cy="point[1]" r="0.28" />
  </g>
</template>
