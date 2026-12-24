<script setup lang="ts">
import { useId } from 'vue'

const id=useId()
// DWG 中 3 处门吊符号相对仓库左边线的位置，按图示摆放，不代表实时坐标。
const gates=[1.5,46.4,97.1]
</script>

<template>
  <div class="steel-rail" role="img" aria-label="铁路装卸侧，货 4 线、货 3 线及三台 40 吨门式起重机位置示意">
    <div class="track" v-for="line in [4,3]" :key="line"><span>货 {{ line }} 线</span></div>
    <svg v-for="x in gates" :key="x" class="gate-crane" viewBox="0 0 32 100" :style="{left:x+'%'}" aria-hidden="true">
      <rect x="2" y="2" width="28" height="7" rx="2" fill="#52647a"/>
      <rect x="2" y="91" width="28" height="7" rx="2" fill="#52647a"/>
      <path d="M9 4H23V96H9Z" fill="#ffedcb" stroke="#bc601a" stroke-width="2"/>
      <path d="M10 5L22 16 10 27 22 38 10 49 22 60 10 71 22 82 10 95" stroke="#df7620" stroke-width="2" fill="none"/>
      <rect x="5" y="16" width="22" height="14" rx="1.5" fill="#f8ad44" stroke="#b65c19"/>
      <rect x="9" y="18" width="14" height="7" fill="#435c77"/>
    </svg>
    <svg class="wagon" viewBox="0 0 280 24" aria-hidden="true">
      <defs>
        <g :id="id+'-car'">
          <rect x="1" y="1" width="87" height="22" rx="3" fill="#516981" stroke="#30455d"/>
          <rect x="5" y="4" width="79" height="16" rx="1" fill="#becdd9"/>
          <path d="M7 6H82M7 10H82M7 14H82M7 18H82" stroke="#728ca6" stroke-width="2"/>
          <path d="M20 3V21M69 3V21" stroke="#405773" stroke-width="3"/>
        </g>
      </defs>
      <path d="M18 12H260" stroke="#354558" stroke-width="5"/>
      <use v-for="n in 3" :key="n" :href="'#'+id+'-car'" :x="(n-1)*95"/>
    </svg>
  </div>
</template>
