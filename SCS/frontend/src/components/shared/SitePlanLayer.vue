<script setup lang="ts">
/**
 * 站场 CAD 底图：按《给大连大.dwg》生成的等比简化拓扑（见 generated/sitePlan.ts）。
 * 只负责画图；围栏、人员、设备由 SafetyMapCanvas 叠在上面。
 *
 * 标注用 HTML 写而不是 SVG 的 <text>：平面图是等比缩放的，SVG 里的字号会跟着缩，窄卡片上只有几个像素。
 * 显隐和字号交给 CSS 容器查询。
 */
import { useId } from 'vue'
import { PLAN_RATIO } from '@/adapters/sitePlan'
import { sitePlan } from '@/generated/sitePlan'
import type { PlanPoint } from '@/types/sitePlan'

withDefaults(defineProps<{ is25d?: boolean }>(), { is25d: false })

const uid = useId()
const siloGradId = `silo-cyl-${uid}`
const shadowFilterId = `shadow-25d-${uid}`

function trace(points: PlanPoint[]): string {
  return points.map(([x, y]) => `${x},${y}`).join(' ')
}

function box([left, top, right, bottom]: [number, number, number, number]) {
  return { x: left, y: top, width: right - left, height: bottom - top }
}

/** 真实米制高度 → SVG 等比视图垂直抬升量（略微放大 2.1x 便于全图一眼分辨建筑高度差）。 */
const M_TO_DZ = 0.16

function buildingHeightM(category: string, planned: boolean): number {
  if (planned || category === 'yard' || category === 'parking') return 0
  switch (category) {
    case 'office': return 12
    case 'dorm': return 11
    case 'warehouse': return 9.5
    case 'industrial_shed': return 8
    case 'utility': return 6
    case 'industrial': return 6
    case 'water': return 5
    case 'gate': return 5.5
    default: return 4.5
  }
}

interface ExtrudedWall { points: string; shade: 'front' | 'side' }
interface ExtrudedBuilding {
  id: string
  category: string
  shadow: string
  walls: ExtrudedWall[]
  roof: string
}

function extrudePolygon(id: string, category: string, polygon: PlanPoint[], heightM: number): ExtrudedBuilding | null {
  if (heightM <= 0 || polygon.length < 3) return null
  const dz = heightM * M_TO_DZ
  const sx = dz * 0.28
  const sy = dz * 0.18
  const walls: ExtrudedWall[] = []
  for (let i = 0; i < polygon.length; i++) {
    const a = polygon[i]!
    const b = polygon[(i + 1) % polygon.length]!
    const dx = b[0] - a[0]
    const dy = b[1] - a[1]
    const shade: 'front' | 'side' = Math.abs(dx) >= Math.abs(dy) ? 'front' : 'side'
    walls.push({
      points: `${a[0]},${a[1]} ${b[0]},${b[1]} ${b[0]},${(b[1] - dz).toFixed(3)} ${a[0]},${(a[1] - dz).toFixed(3)}`,
      shade,
    })
  }
  const roof = polygon.map(([x, y]) => `${x},${(y - dz).toFixed(3)}`).join(' ')
  const shadow = polygon.map(([x, y]) => `${(x + sx).toFixed(3)},${(y + sy).toFixed(3)}`).join(' ')
  return { id, category, shadow, walls, roof }
}

const viewBox = `0 0 100 ${sitePlan.viewHeight}`
const shell = trace(sitePlan.shell)
const greenbelts = sitePlan.greenbelts.map(trace)
const roads = sitePlan.roads.map((road) => ({ width: road.width, points: trace(road.points) }))
const curbs = sitePlan.curbs.map(trace)
const rails = sitePlan.rails.map((rail) => ({ label: rail.label, points: trace(rail.points) }))
const runways = sitePlan.craneRunways.flatMap((runway) => runway.lines.map(trace))
const gantries = sitePlan.gantries.map((gantry) => ({ id: gantry.id, points: trace(gantry.points), raw: gantry.points }))
const buildings = sitePlan.buildings.map((item) => ({
  id: item.id, category: item.category, planned: item.planned, points: trace(item.polygon), raw: item.polygon,
}))
const warehouse = box(sitePlan.warehouse.rect)
const bayLines = sitePlan.warehouse.bayLines.map((x) => ({ x, top: warehouse.y, bottom: warehouse.y + warehouse.height }))
const siloModules = sitePlan.siloModules.map((module) => ({ id: module.id, ...box(module.rect) }))
const rooms = sitePlan.tipperRooms.map((room) => ({ id: room.id, ...box(room.rect), rail: box(room.rail) }))
const weighbridges = sitePlan.weighbridges.map((item) => ({ id: item.id, points: trace(item.polygon) }))

// ---- 2.5D 立体建筑、筒仓、仓库、翻箱室与门吊龙门架预计算 ----
const extrudedBuildings = buildings
  .map((b) => extrudePolygon(b.id, b.category, b.raw, buildingHeightM(b.category, b.planned)))
  .filter((b): b is ExtrudedBuilding => b !== null)

const warehouseDz = 11 * M_TO_DZ
const roomDz = 8.5 * M_TO_DZ
const siloDz = 24 * M_TO_DZ
const gantryDz = 15 * M_TO_DZ

// 按 y 坐标从北向南排序，保证前排（南排）筒仓自然遮挡后排（北排）筒仓
const extrudedSilos = [...sitePlan.silos]
  .sort((a, b) => a.y - b.y)
  .map((s) => ({
    id: s.id,
    cx: s.x,
    cy: s.y,
    topY: Number((s.y - siloDz).toFixed(3)),
    r: s.r,
    bodyPath: `M ${(s.x - s.r).toFixed(3)} ${s.y} A ${s.r} ${(s.r * 0.65).toFixed(3)} 0 0 0 ${(s.x + s.r).toFixed(3)} ${s.y} L ${(s.x + s.r).toFixed(3)} ${(s.y - siloDz).toFixed(3)} L ${(s.x - s.r).toFixed(3)} ${(s.y - siloDz).toFixed(3)} Z`,
  }))

const extrudedGantries = gantries.map((g) => {
  const [p1, p2] = g.raw
  const x = p1?.[0] ?? 0
  const ySouth = Math.max(p1?.[1] ?? 0, p2?.[1] ?? 0)
  const yNorth = Math.min(p1?.[1] ?? 0, p2?.[1] ?? 0)
  return {
    id: g.id,
    x,
    yNorth,
    ySouth,
    topNorth: Number((yNorth - gantryDz).toFixed(3)),
    topSouth: Number((ySouth - gantryDz).toFixed(3)),
    midTopY: Number(((yNorth + ySouth) / 2 - gantryDz).toFixed(3)),
  }
})

/** 标注的落点按平面图的宽高换成百分比，和图形共用同一套视图坐标。 */
const labels = sitePlan.labels.map((label) => ({
  ...label,
  left: `${label.x}%`,
  top: `${(label.y * PLAN_RATIO).toFixed(3)}%`,
}))
</script>

<template>
  <div class="site-plan-layer">
    <svg class="site-plan" :viewBox="viewBox" aria-hidden="true">
      <defs>
        <linearGradient :id="siloGradId" x1="0%" y1="0%" x2="100%" y2="0%">
          <stop offset="0%" stop-color="#a8bdd2" />
          <stop offset="32%" stop-color="#e5eef7" />
          <stop offset="68%" stop-color="#c8d8e8" />
          <stop offset="100%" stop-color="#8da4bc" />
        </linearGradient>
        <filter :id="shadowFilterId" x="-10%" y="-10%" width="125%" height="125%">
          <feDropShadow dx="0.25" dy="0.25" stdDeviation="0.22" flood-color="#1d3247" flood-opacity="0.22" />
        </filter>
      </defs>
      <g v-once>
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
      </g>

      <!-- 2.5D 立体挤出层：建筑体块、11m 钢筋仓库、24m 筒仓群、8.5m 翻箱室、15m 龙门吊 -->
      <g v-if="is25d" class="site-plan__extrusion">
        <!-- 常规建筑体块 -->
        <g v-for="b in extrudedBuildings" :key="`ext-${b.id}`" class="ext-building" :data-category="b.category">
          <polygon class="ext-shadow" :points="b.shadow" />
          <polygon v-for="(w, wi) in b.walls" :key="wi" :class="`ext-wall ext-wall--${w.shade}`" :points="w.points" />
          <polygon class="ext-roof" :points="b.roof" />
        </g>

        <!-- 钢筋仓库 11m 立体大棚与 13 跨屋脊 -->
        <g class="ext-warehouse">
          <rect class="ext-shadow" :x="warehouse.x + 0.45" :y="warehouse.y + 0.35" :width="warehouse.width" :height="warehouse.height" />
          <rect class="ext-wall ext-wall--front" :x="warehouse.x" :y="warehouse.y + warehouse.height - warehouseDz" :width="warehouse.width" :height="warehouseDz" />
          <polygon class="ext-wall ext-wall--side" :points="`${warehouse.x + warehouse.width},${warehouse.y} ${warehouse.x + warehouse.width},${warehouse.y + warehouse.height} ${warehouse.x + warehouse.width},${warehouse.y + warehouse.height - warehouseDz} ${warehouse.x + warehouse.width},${warehouse.y - warehouseDz}`" />
          <rect class="ext-roof ext-roof--warehouse" :x="warehouse.x" :y="warehouse.y - warehouseDz" :width="warehouse.width" :height="warehouse.height" />
          <line
            v-for="(bay, index) in bayLines"
            :key="`ext-bay-${index}`"
            class="ext-bay-ridge"
            :x1="bay.x"
            :y1="bay.top - warehouseDz"
            :x2="bay.x"
            :y2="bay.bottom - warehouseDz"
          />
        </g>

        <!-- 40 座 24m 高筒仓群（圆柱体立面 + 顶盖，从北到南遮挡排序） -->
        <g class="ext-silos">
          <g v-for="s in extrudedSilos" :key="`ext-${s.id}`" class="ext-silo">
            <ellipse class="ext-shadow" :cx="s.cx + 0.35" :cy="s.cy + 0.22" :rx="s.r * 1.05" :ry="s.r * 0.7" />
            <path class="ext-silo__body" :d="s.bodyPath" :fill="`url(#${siloGradId})`" />
            <ellipse class="ext-silo__roof" :cx="s.cx" :cy="s.topY" :rx="s.r" :ry="s.r * 0.65" />
            <circle class="ext-silo__hatch" :cx="s.cx" :cy="s.topY" :r="s.r * 0.2" />
          </g>
        </g>

        <!-- 4 组 8.5m 翻箱卸料室 -->
        <g class="ext-rooms">
          <g v-for="room in rooms" :key="`ext-${room.id}`" class="ext-room">
            <rect class="ext-shadow" :x="room.x + 0.28" :y="room.y + 0.22" :width="room.width" :height="room.height" />
            <rect class="ext-room__wall" :x="room.x" :y="room.y + room.height - roomDz" :width="room.width" :height="roomDz" />
            <rect class="ext-room__roof" :x="room.x" :y="room.y - roomDz" :width="room.width" :height="room.height" />
            <rect class="ext-room__chute" :x="room.rail.x" :y="room.rail.y - roomDz * 0.55" :width="room.rail.width" :height="room.rail.height" />
          </g>
        </g>

        <!-- 6 台 15m 高铁路门吊立体龙门架 -->
        <g class="ext-gantries" :filter="`url(#${shadowFilterId})`">
          <g v-for="g in extrudedGantries" :key="`ext-${g.id}`" class="ext-gantry">
            <line class="ext-gantry__leg" :x1="g.x" :y1="g.yNorth" :x2="g.x" :y2="g.topNorth" />
            <line class="ext-gantry__leg" :x1="g.x" :y1="g.ySouth" :x2="g.x" :y2="g.topSouth" />
            <line class="ext-gantry__brace" :x1="g.x - 0.16" :y1="g.ySouth" :x2="g.x" :y2="g.topSouth" />
            <line class="ext-gantry__brace" :x1="g.x + 0.16" :y1="g.ySouth" :x2="g.x" :y2="g.topSouth" />
            <line class="ext-gantry__beam" :x1="g.x" :y1="g.topNorth" :x2="g.x" :y2="g.topSouth" />
            <rect class="ext-gantry__trolley" :x="g.x - 0.26" :y="g.midTopY - 0.22" width="0.52" height="0.44" rx="0.08" />
          </g>
        </g>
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
