<script setup lang="ts">
import { ref, computed, onMounted } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { ElMessageBox } from 'element-plus'
import { sysApi } from '@/api/sys'
import { useAuthStore } from '@/stores/auth'
import {
  usePreferenceStore,
  THEME_OPTIONS,
  LAYOUT_OPTIONS,
} from '@/stores/preference'

const router = useRouter()
const route = useRoute()
const auth = useAuthStore()
const prefs = usePreferenceStore()

const collapsed = ref(false)
const isSideCollapsed = computed(() => prefs.layout === 'compact' || (prefs.layout === 'side' && collapsed.value))

interface NavMeta {
  nav?: boolean
  title?: string
  icon?: string
  order?: number
  perm?: string
}

interface NavItem {
  id: string
  label: string
  icon: string
  path: string
  perm?: string
  order: number
}

const seenKeys = new Set<string>()
const fallbackNavMenu: NavItem[] = router
  .getRoutes()
  .filter((r) => (r.meta as NavMeta).nav === true)
  .filter((r) => {
    const k = String(r.name ?? r.path)
    if (seenKeys.has(k)) return false
    seenKeys.add(k)
    return true
  })
  .map((r) => {
    const meta = r.meta as NavMeta
    return {
      id: String(r.name ?? r.path),
      label: meta.title ?? String(r.name ?? r.path),
      icon: meta.icon ?? 'Setting',
      path: router.resolve({ name: r.name }).path,
      perm: meta.perm,
      order: meta.order ?? Number.MAX_SAFE_INTEGER,
    }
  })
  .sort((a, b) => a.order - b.order)

const dbMenuItems = ref<NavItem[]>([])
const menuLoaded = ref(false)

const fallbackAllowed = () =>
  fallbackNavMenu.filter((item) => !item.perm || auth.permCodes.has(item.perm))

/** 侧栏菜单：数据库驱动项与已授权的路由注册项取并集，避免库中漏配菜单导致前端页面在侧栏“消失”。 */
function mergeWithRouteFallback(mapped: NavItem[]): NavItem[] {
  const seen = new Set(mapped.map((m) => m.path))
  const merged = [...mapped]
  for (const item of fallbackAllowed()) {
    if (!seen.has(item.path)) {
      merged.push(item)
      seen.add(item.path)
    }
  }
  return merged.sort((a, b) => a.order - b.order)
}

async function loadDynamicSidebar() {
  // 有 Bearer token 时优先向 IAM 拉取并备援 SYS 本地；SSO Cookie 场景直接走 SYS 本地接口（避免跨前缀 404）
  const hasBearer = Boolean(sysApi.token.getToken())
  const trySources = hasBearer
    ? [() => sysApi.iamSelfMenu(), () => sysApi.selfMenu()]
    : [() => sysApi.selfMenu()]
  for (const fn of trySources) {
    try {
      const res = await fn()
      if (res?.items && res.items.length > 0) {
        const registeredPaths = new Set(router.getRoutes().map((r) => r.path))
        const mapped = res.items
          .filter((n) => n.routePath && registeredPaths.has(n.routePath))
          .map((n, idx) => ({
            id: n.stableMenuKey,
            label: n.menuName,
            icon: n.icon || 'Setting',
            path: n.routePath,
            order: n.sortOrder ?? idx + 1,
          }))
          .sort((a, b) => a.order - b.order)
        dbMenuItems.value = mergeWithRouteFallback(mapped)
        menuLoaded.value = true
        return
      }
    } catch {
      // 尝试下一个来源或降级至路由兜底
    }
  }
  dbMenuItems.value = []
  menuLoaded.value = true
}

onMounted(loadDynamicSidebar)

const filteredMenu = computed(() =>
  menuLoaded.value
    ? mergeWithRouteFallback(dbMenuItems.value)
    : fallbackAllowed(),
)
const activeMenu = computed(() => route.path)

function handleSelect(path: string) {
  if (path && path !== route.path) router.push(path)
}

async function handleLogout() {
  try {
    await ElMessageBox.confirm('确定要退出登录吗？', '退出确认', {
      confirmButtonText: '退出',
      cancelButtonText: '取消',
      type: 'warning',
    })
    await auth.logout()
    router.push('/login')
  } catch {
    /* 取消 */
  }
}

const roleNames = computed(() => auth.userRoles.map((r) => r.name).join('、') || '未分配角色')

const prefVisible = ref(false)
</script>

<template>
  <div class="admin-layout" :data-layout="prefs.layout" :class="{ collapsed: isSideCollapsed }">
    <aside v-show="prefs.layout !== 'top'" class="sidebar">
      <div class="sidebar-logo">
        <div class="logo-icon">SYS</div>
        <span v-if="!isSideCollapsed" class="logo-text">系统设置与维护</span>
      </div>

      <el-scrollbar class="sidebar-scroll">
        <el-menu
          :default-active="activeMenu"
          :collapse="isSideCollapsed"
          :collapse-transition="false"
          class="sidebar-menu"
          @select="handleSelect"
        >
          <el-menu-item v-for="item in filteredMenu" :key="item.id" :index="item.path">
            <el-icon><component :is="item.icon" /></el-icon>
            <span>{{ item.label }}</span>
          </el-menu-item>
        </el-menu>
      </el-scrollbar>

      <div v-if="prefs.layout === 'side'" class="sidebar-collapse" @click="collapsed = !collapsed">
        <el-icon><Fold v-if="!collapsed" /><Expand v-else /></el-icon>
      </div>
    </aside>

    <div class="main-area">
      <header class="topbar">
        <div v-if="prefs.layout === 'top'" class="topbar-brand">
          <div class="logo-icon logo-icon-sm">SYS</div>
          <span class="brand-name">系统设置与维护</span>
          <el-menu
            :default-active="activeMenu"
            mode="horizontal"
            class="top-menu"
            @select="handleSelect"
          >
            <el-menu-item v-for="item in filteredMenu" :key="item.id" :index="item.path">
              <el-icon><component :is="item.icon" /></el-icon>
              <span>{{ item.label }}</span>
            </el-menu-item>
          </el-menu>
        </div>
        <div v-else class="topbar-left">
          <span class="page-title">{{ route.meta.title || '系统设置与维护' }}</span>
        </div>

        <div class="topbar-right">
          <el-tooltip content="外观设置：切换皮肤与布局" placement="bottom">
            <el-button circle size="small" class="pref-btn" @click="prefVisible = true">
              <el-icon><Brush /></el-icon>
            </el-button>
          </el-tooltip>
          <el-tag v-if="auth.isSuperAdmin" type="danger" size="small" effect="dark" class="super-tag">超级管理员</el-tag>
          <el-tooltip :content="roleNames" placement="bottom">
            <span class="user-roles">{{ roleNames }}</span>
          </el-tooltip>
          <el-dropdown trigger="click">
            <div class="user-info">
              <el-avatar :size="32" class="user-avatar">{{ auth.currentUser?.name?.charAt(0) || 'U' }}</el-avatar>
              <div class="user-detail">
                <span class="user-name">{{ auth.currentUser?.name }}</span>
                <span class="user-account">{{ auth.currentUser?.username }}</span>
              </div>
              <el-icon><CaretBottom /></el-icon>
            </div>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item disabled>
                  <span style="font-size:12px">账号：{{ auth.currentUser?.username }}</span>
                </el-dropdown-item>
                <el-dropdown-item divided @click="handleLogout">
                  <el-icon><SwitchButton /></el-icon>退出登录
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </header>

      <main class="content">
        <RouterView v-slot="{ Component }">
          <transition name="fade" mode="out-in">
            <component :is="Component" />
          </transition>
        </RouterView>
      </main>
    </div>

    <el-drawer v-model="prefVisible" title="外观设置" size="330px" direction="rtl">
      <div class="pref-section">
        <div class="pref-section-title">皮肤主题（4 套）</div>
        <div class="theme-grid">
          <div
            v-for="t in THEME_OPTIONS"
            :key="t.id"
            class="theme-card"
            :class="{ active: prefs.theme === t.id }"
            @click="prefs.setTheme(t.id)"
          >
            <div class="theme-swatch">
              <span class="sw-sidebar" :style="{ background: t.colors[0] }"></span>
              <span class="sw-primary" :style="{ background: t.colors[1] }"></span>
            </div>
            <div class="theme-meta">
              <div class="theme-name">{{ t.name }}</div>
              <div class="theme-desc">{{ t.desc }}</div>
            </div>
            <el-icon v-if="prefs.theme === t.id" class="theme-check"><Select /></el-icon>
          </div>
        </div>
      </div>

      <div class="pref-section">
        <div class="pref-section-title">布局方式（3 种）</div>
        <div class="layout-grid">
          <div
            v-for="l in LAYOUT_OPTIONS"
            :key="l.id"
            class="layout-card"
            :class="{ active: prefs.layout === l.id }"
            @click="prefs.setLayout(l.id)"
          >
            <div class="layout-thumb" :data-thumb="l.id">
              <span class="thumb-bar"></span>
              <span class="thumb-body"><i></i><i></i></span>
            </div>
            <div class="layout-name">{{ l.name }}</div>
            <div class="layout-desc">{{ l.desc }}</div>
          </div>
        </div>
      </div>

      <el-button plain style="width:100%;margin-top:8px" @click="prefs.reset()">恢复默认（科技蓝 · 左侧菜单）</el-button>
    </el-drawer>
  </div>
</template>

<style scoped lang="scss">
.admin-layout {
  display: flex;
  width: 100vw;
  height: 100vh;
  overflow: hidden;
  background: var(--iam-content-bg);

  &.collapsed .sidebar {
    width: var(--iam-sidebar-collapsed);
  }
  &[data-layout='compact'] .sidebar {
    width: var(--iam-sidebar-collapsed);
  }
  &[data-layout='top'] {
    .topbar {
      padding: 0 24px;
      gap: 16px;
    }
    .topbar-brand {
      flex: 1;
      min-width: 0;
      display: flex;
      align-items: center;
      gap: 28px;
    }
    .top-menu {
      flex: 1;
    }
    .content {
      padding: 20px 24px;
    }
  }
}

.sidebar {
  width: var(--iam-sidebar-width);
  background: var(--iam-sidebar-bg);
  display: flex;
  flex-direction: column;
  transition: width 0.25s;
  flex-shrink: 0;
}
.sidebar-logo {
  height: var(--iam-topbar-height);
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 16px;
  background: var(--iam-sidebar-bg-deep);
  border-bottom: 1px solid var(--iam-sidebar-divider);
  flex-shrink: 0;
}
.logo-icon {
  width: 40px;
  height: 32px;
  border-radius: var(--radius-sm);
  background: var(--iam-primary);
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 13px;
  font-weight: 700;
  color: #fff;
  flex-shrink: 0;
}
.logo-icon-sm {
  width: 34px;
  height: 28px;
  font-size: 12px;
}
.logo-text,
.brand-name {
  font-size: 14px;
  color: var(--iam-sidebar-active);
  font-weight: 600;
  white-space: nowrap;
}
.brand-name {
  color: var(--iam-text-strong);
}
.sidebar-scroll {
  flex: 1;
  overflow: hidden;
}
.sidebar-menu {
  border-right: none;
  background: transparent;
  :deep(.el-menu) {
    border-right: none;
    background: transparent;
  }
  :deep(.el-menu-item) {
    color: var(--iam-sidebar-text);
  }
  :deep(.el-menu-item:hover) {
    background: var(--iam-sidebar-hover-bg) !important;
    color: var(--iam-sidebar-active);
  }
  :deep(.el-menu-item.is-active) {
    color: var(--iam-sidebar-active);
    background: var(--iam-sidebar-active-bg) !important;
    font-weight: 600;
  }
  :deep(.el-menu--collapse .el-menu-item) {
    justify-content: center;
  }
}
.sidebar-collapse {
  height: 44px;
  display: flex;
  align-items: center;
  justify-content: center;
  color: var(--iam-sidebar-text);
  cursor: pointer;
  background: var(--iam-sidebar-bg-deep);
  border-top: 1px solid var(--iam-sidebar-divider);
  transition: color 0.2s;
  &:hover {
    color: var(--iam-sidebar-active);
  }
}

.main-area {
  flex: 1;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  min-width: 0;
}
.topbar {
  height: var(--iam-topbar-height);
  background: var(--iam-topbar-bg);
  border-bottom: 1px solid var(--iam-topbar-border);
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 24px;
  flex-shrink: 0;
  box-shadow: 0 1px 4px rgba(0, 0, 0, 0.04);
}
.topbar-left {
  display: flex;
  align-items: center;
}
.page-title {
  font-size: 16px;
  font-weight: 600;
  color: var(--iam-text-strong);
}
.top-menu {
  border-bottom: none !important;
  background: transparent !important;
  height: 56px;
  :deep(.el-menu-item) {
    color: var(--iam-text-base);
    border-bottom: 3px solid transparent;
    height: 56px;
    line-height: 56px;
  }
  :deep(.el-menu-item:hover) {
    color: var(--iam-primary);
    background: transparent;
  }
  :deep(.el-menu-item.is-active) {
    color: var(--iam-primary);
    border-bottom-color: var(--iam-primary);
    background: transparent;
  }
}
.topbar-right {
  display: flex;
  align-items: center;
  gap: 16px;
}
.pref-btn {
  color: var(--iam-primary);
  border-color: var(--iam-primary);
}
.super-tag {
  font-weight: 500;
}
.user-roles {
  font-size: 12px;
  color: var(--iam-text-muted);
  max-width: 160px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  cursor: help;
}
.user-info {
  display: flex;
  align-items: center;
  gap: 10px;
  cursor: pointer;
  padding: 4px 8px;
  border-radius: 8px;
  transition: background 0.2s;
  &:hover {
    background: var(--el-fill-color-light);
  }
}
.user-avatar {
  background: var(--iam-primary);
  color: #fff;
  font-weight: 600;
}
.user-detail {
  display: flex;
  flex-direction: column;
  line-height: 1.2;
}
.user-name {
  font-size: 13px;
  color: var(--iam-text-strong);
  font-weight: 500;
}
.user-account {
  font-size: 11px;
  color: var(--iam-text-muted);
}
.content {
  flex: 1;
  overflow: auto;
  padding: 20px;
  background: var(--iam-content-bg);
}
.fade-enter-active,
.fade-leave-active {
  transition: opacity 0.15s ease;
}
.fade-enter-from,
.fade-leave-to {
  opacity: 0;
}

.pref-section {
  margin-bottom: 28px;
}
.pref-section-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--iam-text-strong);
  margin-bottom: 12px;
}
.theme-grid {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.theme-card {
  position: relative;
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 10px 12px;
  border: 1px solid var(--el-border-color);
  border-radius: 10px;
  cursor: pointer;
  transition:
    border-color 0.2s,
    box-shadow 0.2s;
  &:hover {
    border-color: var(--iam-primary);
  }
  &.active {
    border-color: var(--iam-primary);
    box-shadow: 0 0 0 2px var(--el-color-primary-light-8);
  }
}
.theme-swatch {
  display: flex;
  width: 56px;
  height: 36px;
  border-radius: 6px;
  overflow: hidden;
  flex-shrink: 0;
  border: 1px solid rgba(0, 0, 0, 0.08);
  .sw-sidebar {
    width: 38%;
    height: 100%;
  }
  .sw-primary {
    flex: 1;
    height: 100%;
  }
}
.theme-meta {
  flex: 1;
  min-width: 0;
}
.theme-name {
  font-size: 13px;
  font-weight: 600;
  color: var(--iam-text-strong);
}
.theme-desc {
  font-size: 11px;
  color: var(--iam-text-muted);
  margin-top: 2px;
}
.theme-check {
  color: var(--iam-primary);
  font-size: 16px;
}
.layout-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 10px;
}
.layout-card {
  border: 1px solid var(--el-border-color);
  border-radius: 10px;
  padding: 10px 8px;
  text-align: center;
  cursor: pointer;
  transition:
    border-color 0.2s,
    box-shadow 0.2s;
  &:hover {
    border-color: var(--iam-primary);
  }
  &.active {
    border-color: var(--iam-primary);
    box-shadow: 0 0 0 2px var(--el-color-primary-light-8);
  }
}
.layout-thumb {
  height: 44px;
  border-radius: 4px;
  background: var(--el-fill-color-light);
  padding: 4px;
  display: flex;
  gap: 3px;
  margin-bottom: 6px;
  overflow: hidden;
  .thumb-bar {
    background: var(--iam-primary);
    border-radius: 2px;
    flex-shrink: 0;
  }
  .thumb-body {
    flex: 1;
    display: flex;
    flex-direction: column;
    gap: 3px;
    i {
      flex: 1;
      background: var(--el-color-primary-light-7);
      border-radius: 2px;
    }
  }
  &[data-thumb='side'] .thumb-bar {
    width: 26%;
    height: 100%;
  }
  &[data-thumb='compact'] .thumb-bar {
    width: 14%;
    height: 100%;
  }
  &[data-thumb='top'] {
    flex-direction: column;
    .thumb-bar {
      width: 100%;
      height: 26%;
    }
  }
}
.layout-name {
  font-size: 12px;
  font-weight: 600;
  color: var(--iam-text-strong);
}
.layout-desc {
  font-size: 10px;
  color: var(--iam-text-muted);
  margin-top: 2px;
}
</style>
