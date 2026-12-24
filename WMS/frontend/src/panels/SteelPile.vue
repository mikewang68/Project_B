<script setup lang="ts">
import { computed, useId } from 'vue'

const props=defineProps<{coil:boolean;value:number;limit:number;amount:number;description:string}>()
const id=useId()
// 总览按同品种最大捆数比较，单跨按货位限重展示。
const stack=computed(()=>{
  if(!(props.limit>0) || !props.value)return []
  const units=props.coil?9:12
  const count=Math.max(1,Math.floor(Math.min(1,props.value/props.limit)*units))
  // 长材平行分层，卷材上层错开半个卷径。仅作相对容量图示。
  const rows=props.coil?[4,3,2]:[3,3,3,3]
  let remaining=count
  return rows.map((width,row)=>{
    const filled=Math.max(0,Math.min(width,remaining))
    remaining-=filled
    return Array.from({length:filled},(_,col)=>{
      if(!props.coil)return {x:12+col*12,y:56+col*6-row*12}
      const offset=col+row/2
      return {x:97-offset*23,y:55+offset*4-row*19}
    })
  }).filter(row=>row.length)
})
</script>

<template>
  <svg class="steel-stack" viewBox="0 0 128 86" aria-hidden="true">
    <title>{{ description }}</title>
    <defs>
      <linearGradient :id="id+'-shine'" x2="0" y2="1">
        <stop stop-color="#fff" stop-opacity=".15"/>
        <stop offset=".2" stop-color="#fff" stop-opacity=".58"/>
        <stop offset=".43" stop-color="#fff" stop-opacity="0"/>
        <stop offset=".86" stop-color="#0b1834" stop-opacity=".38"/>
        <stop offset="1" stop-color="#0b1834" stop-opacity=".58"/>
      </linearGradient>
      <g :id="id+'-unit'" fill="currentColor">
        <ellipse v-if="coil" cx="5" cy="9" rx="13" ry="3.5" fill="#152848" opacity=".22"/>
        <path v-else d="M-4 4L81 -11L89 -8L2 8Z" fill="#0d2343" opacity=".45"/>
        <g v-if="coil">
          <!-- 盘条的卷身、绕线、捆扎带和端面 -->
          <g transform="skewY(-10)">
            <ellipse cx="13" rx="10" ry="11"/>
            <path d="M0 -11H13A10 11 0 0 1 13 11H0Z"/>
            <path d="M0 -11H13A10 11 0 0 1 13 11H0Z" :fill="'url(#'+id+'-shine)'"/>
            <path v-for="n in 5" :key="n" :transform="'translate('+n*2.4+' 0)'"
              d="M0 -11A10 11 0 0 1 0 11" fill="none" stroke="#182649" stroke-opacity=".42" stroke-width=".9"/>
            <path d="M3 -10.4H15M9 5H21" stroke="#eef5ff" stroke-width="1.6" stroke-opacity=".85"/>
          </g>
          <ellipse rx="10" ry="11" stroke="#11254a" stroke-opacity=".5"/>
          <ellipse rx="8" ry="9" fill="none" stroke="white" stroke-opacity=".55"/>
          <path d="M0 -10.5V10.5M-8 -5L8 5M-8 5L8 -5" stroke="#e1e7f4" stroke-width="1.5"/>
          <ellipse rx="5" ry="5.7" fill="#172545" stroke="currentColor" stroke-width="1.4"/>
          <path d="M-4 3Q1 6 3 -3Q5 0 4 3Q0 8 -4 3" fill="#acbde1"/>
        </g>
        <g v-else>
          <!-- 斜视钢捆，绑带随每一捆一起堆叠 -->
          <g transform="skewY(-10)">
            <rect x="0" y="-6" width="86" height="12" rx="4"/>
            <rect x="0" y="-6" width="86" height="12" rx="4" :fill="'url(#'+id+'-shine)'"/>
            <path d="M1 -4H84M2 -1H86M2 2H86M2 5H84" stroke="#102648" stroke-opacity=".44" stroke-width=".85"/>
            <path d="M5 -3H84M4 0H86M4 3H85" stroke="white" stroke-opacity=".5" stroke-width=".8"/>
            <path d="M18 -6Q25 -2 20 6M62 -6Q69 -2 64 6" fill="none" stroke="#243e56" stroke-width="3.8"/>
            <path d="M17 -6Q24 -2 19 6M61 -6Q68 -2 63 6" fill="none" stroke="#e0e9f6" stroke-width="2.4"/>
          </g>
          <circle r="6.4" stroke="#172744" stroke-opacity=".55"/>
          <circle r="6" fill="#0c1c3f" opacity=".5"/>
          <g fill="#e5f2ff">
            <circle r="1.45"/>
            <circle v-for="n in 6" :key="n" :transform="'rotate('+n*60+')'" cy="-3.75" r="1.4"/>
          </g>
        </g>
      </g>
    </defs>
    <!-- 空位保留同一透视底座和两根垫木，便于横向比较 -->
    <path d="M3 66L89 50L125 68L39 84Z" fill="#1d3459" opacity=".13"/>
    <path d="M3 61L39 78L125 63V67L39 82L3 65Z" fill="#879ab2"/>
    <path d="M3 61L39 78V82L3 65Z" fill="#607793"/>
    <path d="M3 61L89 46L125 63L39 78Z" fill="#d6e0ed" stroke="#96aac0" stroke-width=".8"/>
    <path d="M11 62L88 49L117 62L40 75Z" stroke="#fff" stroke-width="1.5" stroke-dasharray="5 3" fill="none"/>
    <g v-for="offset in [0,56]" :key="offset" :transform="'translate('+offset+' '+(-offset*.175)+')'">
      <path d="M14 56L46 71L53 70V74L46 75L14 60Z" fill="#536987"/>
      <path d="M14 56L21 55L53 70L46 71Z" fill="#94a9c1"/>
      <path d="M46 71L53 70V74L46 75Z" fill="#df9b36"/>
    </g>
    <g v-for="(row,layer) in stack" :key="layer" class="pile-layer">
      <g v-if="!coil && layer" :transform="'translate(0 '+(-12*layer)+')'">
        <path d="M7 61L94 46L120 59L35 74Z" fill="#102749" opacity=".36"/>
        <path d="M21 57L56 74L62 73L27 56Z M72 48L107 65L113 64L78 47Z"
          fill="#e7c890" stroke="#936c36" stroke-width=".65"/>
      </g>
      <use v-for="(piece,i) in row" :key="i" :href="'#'+id+'-unit'" :x="piece.x" :y="piece.y"/>
    </g>
    <text v-if="!stack.length" x="64" y="38" font-size="24" text-anchor="middle" fill="currentColor">{{ amount?'?':'＋' }}</text>
  </svg>
</template>
