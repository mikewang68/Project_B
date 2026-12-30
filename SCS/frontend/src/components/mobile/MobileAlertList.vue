<script setup lang="ts">
import { computed, ref } from 'vue'
import MobileAlertCard from './MobileAlertCard.vue'
import { useIncidentStore } from '@/stores/incident'

const store = useIncidentStore()
const filters = ['全部', '待接单', '处置中', '待复核'] as const
const filter = ref<(typeof filters)[number]>('全部')

const list = computed(() => {
  switch (filter.value) {
    case '待接单': return store.pending
    case '处置中': return store.handling
    case '待复核': return store.reviewing
    default: return store.dispatched
  }
})
</script>

<template>
  <div class="m-list">
    <header class="m-page-head">
      <h2>现场告警</h2>
      <p>最新告警在前，点击卡片查看详情并处置</p>
    </header>

    <div class="m-segmented">
      <button
        v-for="f in filters"
        :key="f"
        type="button"
        :data-active="filter === f"
        @click="filter = f"
      >{{ f }}</button>
    </div>

    <div class="m-list__body">
      <MobileAlertCard v-for="i in list" :key="i.id" :incident="i" />
      <p v-if="list.length === 0" class="m-list__empty">当前筛选下暂无告警</p>
    </div>
  </div>
</template>
