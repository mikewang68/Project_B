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
  /** 镂空内环列表（如露天堆放区扣除维修间、轮胎起重机区扣除卫生间、散料门吊扣除翻箱室）。 */
  holes?: FencePoint[][] | undefined
  /** 外围逻辑缓冲区（隔离带）距离，米。 */
  bufferDistance?: number | undefined
  /** 等比视图的高度，见 adapters/sitePlan.ts。 */
  viewHeight?: number
  tone: FenceTone
  selected?: boolean
  preview?: boolean
  /** 2.5D 立体模式：在围栏轮廓上竖起半透明安全光幕围墙。 */
  is25d?: boolean
  /** 2.5D 光幕高度（SVG 视图单位）。 */
  curtainHeight?: number
}>(), { holes: undefined, bufferDistance: undefined, viewHeight: 100, selected: false, preview: false, is25d: false, curtainHeight: 0.9 })

const maskId = useId()
const curtainGradId = `curtain-${useId()}`

const vertices = computed(() => props.points.map((point) => toPlanView(point.x, point.y, props.viewHeight)))
const polygonPoints = computed(() => vertices.value.map(([x, y]) => `${x},${y}`).join(' '))
const ringPath = computed(() => `M${polygonPoints.value}Z`)
const holePaths = computed(() => (props.holes ?? [])
  .filter((ring) => ring.length >= 3)
  .map((ring) => `M${ring.map((point) => toPlanView(point.x, point.y, props.viewHeight).join(',')).join(' ')}Z`))
const corePath = computed(() => (holePaths.value.length ? `${ringPath.value} ${holePaths.value.join(' ')}` : ''))

/** 2.5D 半透明光幕围墙：按边从北向南排序后竖起垂直渐隐光幕 + 顶部光束边框 + 转角立柱。 */
const showCurtain = computed(() => props.is25d && !props.preview && props.curtainHeight > 0 && vertices.value.length >= 3)
const curtainWalls = computed(() => {
  if (!showCurtain.value) return []
  const pts = vertices.value
  const h = props.curtainHeight
  const walls: Array<{ points: string; avgY: number }> = []
  for (let i = 0; i < pts.length; i++) {
    const a = pts[i]!
    const b = pts[(i + 1) % pts.length]!
    walls.push({
      points: `${a[0]},${a[1]} ${b[0]},${b[1]} ${b[0]},${(b[1] - h).toFixed(3)} ${a[0]},${(a[1] - h).toFixed(3)}`,
      avgY: (a[1] + b[1]) / 2,
    })
  }
  return walls.sort((x, y) => x.avgY - y.avgY)
})
const curtainTopPath = computed(() => {
  if (!showCurtain.value) return ''
  const h = props.curtainHeight
  return `M${vertices.value.map(([x, y]) => `${x},${(y - h).toFixed(3)}`).join(' ')}Z`
})
const curtainPosts = computed(() => {
  if (!showCurtain.value || vertices.value.length > 12) return []
  const h = props.curtainHeight
  return vertices.value.map(([x, y]) => ({ x, y1: y, y2: Number((y - h).toFixed(3)) }))
})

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
    <!-- 物理/电子围栏核心红线区域（存在镂空内环时用 evenodd 挖孔） -->
    <path v-if="vertices.length >= 3 && corePath" class="fence-core" fill-rule="evenodd" :d="corePath" />
    <polygon v-else-if="vertices.length >= 3" :points="polygonPoints" />
    <polyline v-else-if="vertices.length > 1" :points="polygonPoints" />

    <!-- 2.5D 半透明安全光幕围墙 -->
    <g v-if="showCurtain" class="fence-curtain" aria-hidden="true">
      <defs>
        <linearGradient :id="curtainGradId" x1="0" y1="1" x2="0" y2="0">
          <stop offset="0%" class="fence-curtain-stop-base" />
          <stop offset="65%" class="fence-curtain-stop-mid" />
          <stop offset="100%" class="fence-curtain-stop-top" />
        </linearGradient>
      </defs>
      <polygon
        v-for="(wall, idx) in curtainWalls"
        :key="`cw-${idx}`"
        class="fence-curtain-wall"
        :points="wall.points"
        :fill="`url(#${curtainGradId})`"
      />
      <line
        v-for="(post, idx) in curtainPosts"
        :key="`cp-${idx}`"
        class="fence-curtain-post"
        :x1="post.x"
        :y1="post.y1"
        :x2="post.x"
        :y2="post.y2"
      />
      <path class="fence-curtain-top" :d="curtainTopPath" />
    </g>

    <circle v-for="(point, index) in (preview ? vertices : [])" :key="index" class="fence-vertex" :cx="point[0]" :cy="point[1]" r="0.28" />
  </g>
</template>
