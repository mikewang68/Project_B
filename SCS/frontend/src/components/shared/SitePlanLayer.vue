<script setup lang="ts">
/**
 * 站场 CAD 底图：按《给大连大.dwg》生成的等比简化拓扑（见 generated/sitePlan.ts）。
 * 只负责画图；围栏、人员、设备由 SafetyMapCanvas 叠在上面。
 *
 * 标注用 HTML 写而不是 SVG 的 <text>：平面图是等比缩放的，SVG 里的字号会跟着缩，窄卡片上只有几个像素。
 * 显隐和字号交给 CSS 容器查询。
 */
import { PLAN_RATIO } from '@/adapters/sitePlan'
import { sitePlan } from '@/generated/sitePlan'
import type { PlanPoint } from '@/types/sitePlan'

function trace(points: PlanPoint[]): string {
  return points.map(([x, y]) => `${x},${y}`).join(' ')
}

function box([left, top, right, bottom]: [number, number, number, number]) {
  return { x: left, y: top, width: right - left, height: bottom - top }
}

const viewBox = `0 0 100 ${sitePlan.viewHeight}`
const shell = trace(sitePlan.shell)
const greenbelts = sitePlan.greenbelts.map(trace)
const roads = sitePlan.roads.map((road) => ({ width: road.width, points: trace(road.points) }))
const curbs = sitePlan.curbs.map(trace)
const rails = sitePlan.rails.map((rail) => ({ label: rail.label, points: trace(rail.points) }))
const runways = sitePlan.craneRunways.flatMap((runway) => runway.lines.map(trace))
const gantries = sitePlan.gantries.map((gantry) => ({ id: gantry.id, points: trace(gantry.points) }))
const buildings = sitePlan.buildings.map((item) => ({
  id: item.id, category: item.category, planned: item.planned, points: trace(item.polygon),
}))
const warehouse = box(sitePlan.warehouse.rect)
const bayLines = sitePlan.warehouse.bayLines.map((x) => ({ x, top: warehouse.y, bottom: warehouse.y + warehouse.height }))
const siloModules = sitePlan.siloModules.map((module) => ({ id: module.id, ...box(module.rect) }))
const rooms = sitePlan.tipperRooms.map((room) => ({ id: room.id, ...box(room.rect), rail: box(room.rail) }))
const weighbridges = sitePlan.weighbridges.map((item) => ({ id: item.id, points: trace(item.polygon) }))
/** 标注的落点按平面图的宽高换成百分比，和图形共用同一套视图坐标。 */
const labels = sitePlan.labels.map((label) => ({
  ...label,
  left: `${label.x}%`,
  top: `${(label.y * PLAN_RATIO).toFixed(3)}%`,
}))
</script>

<template>
  <!-- 数据是构建期生成的常量，画一次即可 -->
  <div v-once class="site-plan-layer">
    <svg class="site-plan" :viewBox="viewBox" aria-hidden="true">
      <polygon class="site-plan__shell" :points="shell" />
      <g class="site-plan__green">
        <polygon v-for="(belt, index) in greenbelts" :key="`belt-${index}`" :points="belt" />
      </g>
      <g class="site-plan__roads">
        <polyline
          v-for="(road, index) in roads"
          :key="`road-${index}`"
          class="site-plan__road"
          :points="road.points"
          :stroke-width="road.width"
        />
      </g>
      <polyline
        v-for="(curb, index) in curbs"
        :key="`curb-${index}`"
        class="site-plan__curb"
        :points="curb"
      />
      <g class="site-plan__parking">
        <circle v-for="([x, y], index) in sitePlan.parkingPoints" :key="index" :cx="x" :cy="y" r="0.06" />
      </g>
      <g class="site-plan__rails">
        <polyline
          v-for="rail in rails"
          :key="rail.label"
          class="site-plan__rail"
          :points="rail.points"
        />
        <polyline
          v-for="(line, index) in runways"
          :key="`runway-${index}`"
          class="site-plan__runway"
          :points="line"
        />
        <polyline
          v-for="gantry in gantries"
          :key="gantry.id"
          class="site-plan__gantry"
          :points="gantry.points"
        />
      </g>
      <polygon v-for="item in sitePlan.annexes" :key="item.id" :class="`site-plan__${item.kind}`" :points="trace(item.polygon)" />
      <g class="site-plan__buildings">
        <polygon
          v-for="item in buildings"
          :key="item.id"
          class="site-plan__building"
          :class="{ 'is-planned': item.planned }"
          :data-category="item.category"
          :points="item.points"
        />
        <rect
          class="site-plan__warehouse"
          :x="warehouse.x"
          :y="warehouse.y"
          :width="warehouse.width"
          :height="warehouse.height"
        />
        <line
          v-for="(bay, index) in bayLines"
          :key="`bay-${index}`"
          class="site-plan__bay"
          :x1="bay.x"
          :y1="bay.top"
          :x2="bay.x"
          :y2="bay.bottom"
        />
        <rect
          v-for="module in siloModules"
          :key="module.id"
          class="site-plan__silo-module"
          :x="module.x"
          :y="module.y"
          :width="module.width"
          :height="module.height"
        />
        <circle
          v-for="(silo, index) in sitePlan.silos"
          :key="`silo-${index}`"
          class="site-plan__silo"
          :cx="silo.x"
          :cy="silo.y"
          :r="silo.r"
        />
        <template v-for="room in rooms" :key="room.id">
          <rect class="site-plan__room" :x="room.x" :y="room.y" :width="room.width" :height="room.height" />
          <rect class="site-plan__tipper-rail" :x="room.rail.x" :y="room.rail.y" :width="room.rail.width" :height="room.rail.height" />
        </template>
        <polygon
          v-for="scale in weighbridges"
          :key="scale.id"
          class="site-plan__weighbridge"
          :points="scale.points"
        />
      </g>
    </svg>
    <div class="site-plan__labels" aria-hidden="true">
      <span
        v-for="(label, index) in labels"
        :key="`label-${index}`"
        class="site-plan__label"
        :class="[`site-plan__label--${label.level}`, `is-${label.align}`]"
        :style="{ left: label.left, top: label.top }"
      >{{ label.text }}</span>
    </div>
  </div>
</template>
