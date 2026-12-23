<script setup lang="ts">
import { computed } from 'vue'
import { ArrowDown, Expand } from '@element-plus/icons-vue'
import { ElDropdown, ElDropdownItem, ElDropdownMenu } from 'element-plus/es'
import type { LiveState } from '@/api/live'
import { useOperationsStore } from '@/stores/operations'
import { useAuthStore } from '@/stores/auth'
import { usePlatformConfigStore } from '@/stores/platformConfig'

const auth = useAuthStore()
const platformConfig = usePlatformConfigStore()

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
  shift: string
  connection: LiveState
  usingFallback: boolean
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
  if (props.usingFallback) return '演示数据'
  if (props.connection === 'online') return '云边连接正常'
  if (props.connection === 'connecting') return '正在连接'
  return '云边连接中断'
})

const chipState = computed(() => {
  if (autonomy.value || recovering.value) return 'autonomy'
  return props.usingFallback ? 'fallback' : props.connection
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

      <div class="shift-chip">
        <small>当前班次</small>
        <b>{{ shift }}</b>
      </div>

      <RouterLink class="connection-chip" to="/operations" :data-state="chipState" :title="`${connectionText} · 查看运维监控`">
        <i></i><span>{{ connectionText }}</span>
      </RouterLink>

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
  </header>
</template>
