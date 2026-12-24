<script setup lang="ts">
import { computed } from 'vue'
import SteelPile from './SteelPile.vue'
import { type Place, fmt, known, loadPercent, qty, slotStatus, unknown } from './board'

const props=defineProps<{place:Place}>()
const lot=computed(()=>props.place.lots[0])
const coil=computed(()=>lot.value?.name==='盘条')
const kg=computed(()=>known(props.place))
const pending=computed(()=>unknown(props.place))
const amount=computed(()=>qty(props.place))
const percent=computed(()=>loadPercent(kg.value,props.place.limitKg,pending.value))
const description=computed(()=>[
  '已知实重 '+fmt(kg.value)+' kg',
  props.place.limitKg>0?'限重 '+fmt(props.place.limitKg)+' kg':'未设限重',
  pending.value?pending.value+' 捆待核重':''
].filter(Boolean).join(' · '))

</script>

<template>
  <span class="stack-head"><b>{{ place.code }}</b><small class="lab-pill">{{ slotStatus(place) }}</small></span>
  <SteelPile :coil="coil" :amount="amount" :value="kg" :limit="place.limitKg" :description="description"/>

  <span class="stack-material">{{ lot?.name || place.material || (slotStatus(place)==='空位'?'可存放':'无库存') }} {{ lot?.spec.split(' ').at(-1) }}</span>
  <span class="stack-values" :title="description"><span>{{ amount }} 捆</span><strong>{{ percent }}</strong></span>
</template>
