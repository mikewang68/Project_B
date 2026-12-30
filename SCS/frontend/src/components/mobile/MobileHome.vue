<script setup lang="ts">
import { computed } from 'vue'
import { useRouter } from 'vue-router'
import { ArrowRight, Avatar, CircleCheck, Clock, WarningFilled } from '@element-plus/icons-vue'
import { useAuthStore } from '@/stores/auth'
import { useIncidentStore } from '@/stores/incident'
import { useLiveStore } from '@/stores/live'

const auth = useAuthStore()
const store = useIncidentStore()
const liveStore = useLiveStore()
const router = useRouter()

const cards = computed(() => [
  { label: '待接单', value: store.pendingCount, tone: 'red' },
  { label: '处置中', value: store.handling.length, tone: 'amber' },
  { label: '紧急', value: store.urgentOpen.length, tone: 'danger' },
  { label: '已关闭', value: store.closedCount, tone: 'green' },
])

// 班组、班次只显示登录账号里真实存在的内容
const userMeta = computed(() => [auth.roleLabel, auth.team, auth.shift].filter(Boolean).join(' · '))
</script>

<template>
  <div class="m-home">
    <header class="m-hero">
      <div class="m-hero__user">
        <span class="m-hero__avatar"><el-icon :size="22"><Avatar /></el-icon></span>
        <div>
          <b>{{ auth.displayName }}</b>
          <small>{{ userMeta }}</small>
        </div>
      </div>
      <span class="m-hero__online" :data-online="liveStore.online">
        <i></i>{{ liveStore.online ? '在线' : '重连中' }}
      </span>
    </header>

    <button v-permission="{permission:'safety:module:alert:handle',menu:'SCS:mobile-alerts',action:'EDIT'}"
      type="button" class="m-btn m-btn--primary m-btn--block m-home__report-btn" @click="router.push('/mobile/hazards')">现场异常填报</button>

    <section class="m-stat-grid">
      <div v-for="c in cards" :key="c.label" class="m-stat" :data-tone="c.tone">
        <b>{{ c.value }}</b><span>{{ c.label }}</span>
      </div>
    </section>

    <section class="m-block">
      <div class="m-block__head">
        <h3><el-icon><WarningFilled /></el-icon>待接单告警</h3>
        <RouterLink to="/mobile/alerts" class="m-block__more">全部<el-icon><ArrowRight /></el-icon></RouterLink>
      </div>
      <div v-if="store.pending.length === 0" class="m-empty">
        <el-icon :size="22"><CircleCheck /></el-icon>
        <p>暂无待接单告警，现场风险平稳</p>
      </div>
      <RouterLink
        v-for="i in store.pending"
        :key="i.id"
        :to="`/mobile/alert/${i.id}`"
        class="m-quick-row"
        :data-risk="i.risk"
      >
        <span class="m-quick-row__risk">{{ i.risk }}</span>
        <div>
          <b>{{ i.title }}</b>
          <small>{{ i.area }} · {{ i.time }}</small>
        </div>
        <el-icon class="m-quick-row__go"><ArrowRight /></el-icon>
      </RouterLink>
    </section>

    <section class="m-block">
      <div class="m-block__head"><h3><el-icon><Clock /></el-icon>处置中</h3></div>
      <div v-for="i in store.handling" :key="i.id" class="m-quick-row" :data-risk="i.risk" @click="router.push(`/mobile/alert/${i.id}`)">
        <span class="m-quick-row__risk">{{ i.risk }}</span>
        <div>
          <b>{{ i.title }}</b>
          <small>{{ i.area }} · {{ i.status }}</small>
        </div>
        <el-icon class="m-quick-row__go"><ArrowRight /></el-icon>
      </div>
    </section>
  </div>
</template>
