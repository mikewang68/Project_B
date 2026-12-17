<script setup lang="ts">
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import { dtsAlertQuery } from '@/router/dtsAlertReturn'

const route = useRoute()
const sourceAlert = computed(() => dtsAlertQuery(route.query))
</script>

<template>
  <main role="alert">
    <h1>当前账号无权访问此功能</h1>
    <p v-if="sourceAlert">来源事件 {{ sourceAlert.eventId }}</p>
    <p>请通过统一入口选择已授权的功能。</p>
    <a href="/">返回本系统</a>
  </main>
</template>
