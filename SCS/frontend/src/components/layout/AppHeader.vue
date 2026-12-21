<script setup lang="ts">
import { computed } from 'vue'
import { ArrowDown, Expand } from '@element-plus/icons-vue'
import { ElDropdown, ElDropdownItem, ElDropdownMenu } from 'element-plus/es'
import type { LiveState } from '@/api/live'
import { useOperationsStore } from '@/stores/operations'
import { useAuthStore } from '@/stores/auth'
const auth=useAuthStore()
async function logout(){
  const response=await fetch('/api/v1/auth/sso/logout',{method:'POST',credentials:'same-origin',headers:{'X-SCS-CSRF':auth.user?.csrfToken??''}})
  if(response.ok){window.dispatchEvent(new CustomEvent('scs:unauthenticated'));window.location.assign('/')}
}
function onUserCommand(command: string | number | object){
  if(command==='logout') void logout()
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

function connectionText(): string {
  if (autonomy.value) return '离线自治运行'
  if (recovering.value) return '链路恢复中'
  if (props.usingFallback) return '演示数据'
  if (props.connection === 'online') return '云边连接正常'
  if (props.connection === 'connecting') return '正在连接'
  return '云边连接中断'
}
function chipState(): string {
  if (autonomy.value || recovering.value) return 'autonomy'
  return props.usingFallback ? 'fallback' : props.connection
}
</script>

<template>
  <header class="app-header">
    <button class="header-menu-button" type="button" aria-label="打开导航" @click="$emit('menu')">
      <el-icon><Expand /></el-icon>
    </button>

    <div class="header-heading">
      <div class="header-eyebrow">B PROJECT / SAFETY OPERATIONS</div>
      <h1>{{ title }}</h1>
      <p>{{ subtitle }}</p>
    </div>

    <div class="header-actions">
      <div class="shift-chip">
        <small>当前班次</small>
        <b>{{ shift }}</b>
      </div>

      <RouterLink class="connection-chip" to="/operations" :data-state="chipState()" :title="`${connectionText()} · 查看运维监控`">
        <i></i><span>{{ connectionText() }}</span>
      </RouterLink>

      <ElDropdown trigger="click" @command="onUserCommand">
        <button class="header-user" type="button" aria-label="当前用户菜单">
          <span class="header-avatar">{{auth.displayName.slice(0,1)}}</span>
          <span class="header-user__copy"><b>{{auth.displayName}}</b><small>{{auth.roleLabel}}</small></span>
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
