<script setup lang="ts">
import { computed, shallowRef } from 'vue'
import { ArrowDown, Expand, QuestionFilled } from '@element-plus/icons-vue'
import { ElDropdown, ElDropdownItem, ElDropdownMenu } from 'element-plus/es'
import type { LiveConnection } from '@/api/live'
import { useOperationsStore } from '@/stores/operations'
import { useAuthStore } from '@/stores/auth'
import { usePlatformConfigStore } from '@/stores/platformConfig'
import QuickGuideDrawer from './QuickGuideDrawer.vue'

const auth = useAuthStore()
const platformConfig = usePlatformConfigStore()
const guideOpen = shallowRef(false)

async function logout() {
  const response = await fetch('/api/v1/auth/sso/logout', {
    method: 'POST',
    credentials: 'same-origin',
    headers: { 'X-SCS-CSRF': auth.user?.csrfToken ?? '' },
  })
  if (response.ok) {
    window.dispatchEvent(new CustomEvent('scs:unauthenticated'))
    window.location.assign('/')
  }
}

function onUserCommand(command: string | number | object) {
  if (command === 'logout') void logout()
}

const props = defineProps<{
  title: string
  subtitle: string
  /** 没有班次来源时传空字符串，顶栏不显示该项 */
  shift: string
  /** polling：当前账号没有实时推送通道，页面靠定时重新读取 */
  connection: LiveConnection | 'polling'
}>()

defineEmits<{ menu: [] }>()

const ops = useOperationsStore()
const autonomy = computed(() => ops.linkState === 'disconnected' || ops.linkState === 'link-error')
const recovering = computed(() => ops.linkState === 'recovering')

const activeScopeLabel = computed(() => {
  const projectId = auth.activeProjectId
  if (!projectId) return ''
  const projectLabel = platformConfig.resolveProjectName(projectId)
  const regionLabel = platformConfig.resolveRegionName(projectId, auth.activeRegionId)
  return regionLabel ? `${projectLabel} / ${regionLabel}` : projectLabel
})

const headerEyebrow = computed(() => {
  if (platformConfig.siteTitle) {
    return activeScopeLabel.value
      ? `${platformConfig.siteTitle} · ${activeScopeLabel.value}`
      : platformConfig.siteTitle
  }
  if (activeScopeLabel.value) {
    return `${activeScopeLabel.value} · SAFETY OPERATIONS`
  }
  return 'SAFETY OPERATIONS'
})

const connectionText = computed(() => {
  if (autonomy.value) return '离线自治运行'
  if (recovering.value) return '链路恢复中'
  switch (props.connection) {
    case 'connected': return '实时连接正常'
    case 'connecting': return '正在连接'
    case 'reconnecting': return '正在重连'
    case 'polling': return '定时刷新'
    default: return '实时连接中断'
  }
})

const chipState = computed(() => {
  if (autonomy.value || recovering.value) return 'autonomy'
  if (props.connection === 'connected' || props.connection === 'polling') return 'online'
  return props.connection === 'disconnected' ? 'offline' : 'connecting'
})
</script>

<template>
  <header class="app-header">
    <button class="header-menu-button" type="button" aria-label="打开导航" @click="$emit('menu')">
      <el-icon><Expand /></el-icon>
    </button>

    <div class="header-heading">
      <div class="header-eyebrow">{{ headerEyebrow }}</div>
      <h1>{{ title }}</h1>
      <p>{{ subtitle }}</p>
    </div>

    <div class="header-actions">
      <div v-if="activeScopeLabel" class="shift-chip" data-testid="active-scope-chip">
        <small>当前项目域</small>
        <b>{{ activeScopeLabel }}</b>
      </div>

      <div v-if="shift" class="shift-chip" data-testid="shift-chip">
        <small>当前班次</small>
        <b>{{ shift }}</b>
      </div>

      <RouterLink class="connection-chip" to="/operations" :data-state="chipState" :title="`${connectionText} · 查看运维监控`">
        <i></i><span>{{ connectionText }}</span>
      </RouterLink>

      <button
        type="button"
        class="header-guide-button"
        data-testid="quick-guide-btn"
        aria-label="打开使用指引"
        :aria-expanded="guideOpen"
        title="查看值班闭环动线、模块分工与术语速查"
        @click="guideOpen = true"
      >
        <el-icon><QuestionFilled /></el-icon>
        <span>使用指引</span>
      </button>

      <ElDropdown trigger="click" @command="onUserCommand">
        <button class="header-user" type="button" aria-label="当前用户菜单">
          <span class="header-avatar">{{ auth.displayName.slice(0, 1) }}</span>
          <span class="header-user__copy"><b>{{ auth.displayName }}</b><small>{{ auth.roleLabel }}</small></span>
          <el-icon><ArrowDown /></el-icon>
        </button>
        <template #dropdown>
          <ElDropdownMenu>
            <ElDropdownItem command="logout">退出登录</ElDropdownItem>
          </ElDropdownMenu>
        </template>
      </ElDropdown>
    </div>

    <QuickGuideDrawer v-model="guideOpen" />
  </header>
</template>
