import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { useWorkspaceStore } from '@/stores/workspace'

const routes: RouteRecordRaw[] = [
  {
    path: '/login',
    name: 'login',
    component: () => import('@/views/LoginView.vue'),
    meta: { title: '登录', requiresAuth: false },
  },
  {
    path: '/',
    ...(import.meta.env.BASE_URL === '/' ? { alias: '/iam' } : {}),
    component: () => import('@/layouts/AdminLayout.vue'),
    meta: { requiresAuth: true },
    redirect: '/system/users',
    children: [
      {
        path: 'system/scope-management',
        name: 'scope-management',
        component: () => import('@/views/system/ScopeManagementView.vue'),
        meta: { title: '分级人员与权限', scopeManagement: true },
      },
      {
        path: 'account/scope',
        name: 'account-scope',
        component: () => import('@/views/system/AccountScopeView.vue'),
        meta: { title: '我的权限范围', scopeContext: true },
      },
      {
        path: 'system/addresses',
        name: 'system-addresses',
        component: () => import('@/views/system/NavigationAddressView.vue'),
        meta: { title: '系统访问地址', nav: true, icon: 'Link', order: 10, menuPerm: 'iam:menu:tree:view', navConfigManager: true },
      },
      {
        path: 'system/users',
        name: 'system-users',
        component: () => import('@/views/system/UserManageView.vue'),
        meta: { title: '用户管理', nav: true, icon: 'UserFilled', order: 20, perm: 'iam:user:list:view' },
      },
      {
        path: 'system/roles',
        name: 'system-roles',
        component: () => import('@/views/system/RoleManageView.vue'),
        meta: { title: '角色管理', nav: true, icon: 'Avatar', order: 30, perm: 'iam:role:list:view' },
      },
      {
        path: 'system/menus',
        name: 'system-menus',
        component: () => import('@/views/system/MenuPermView.vue'),
        meta: { title: '菜单与权限', nav: true, icon: 'Menu', order: 40, perm: 'iam:menu:tree:view' },
      },
      {
        path: 'system/navigation-menus',
        name: 'system-navigation-menus',
        component: () => import('@/views/system/NavigationMenuAdminView.vue'),
        meta: { title: '导航菜单维护', nav: true, icon: 'Operation', order: 50, perm: 'iam:menu:tree:view', navConfigManager: true },
      },
      {
        path: 'system/health',
        name: 'system-health',
        component: () => import('@/views/system/PermissionHealthView.vue'),
        meta: { title: '权限健康', nav: true, icon: 'DataAnalysis', order: 60, perm: 'iam:role:list:view' },
      },
    ],
  },
  {
    path: '/403',
    name: 'forbidden',
    component: () => import('@/views/ForbiddenView.vue'),
    meta: { title: '无权限访问', requiresAuth: true },
  },
  {
    path: '/:pathMatch(.*)*',
    redirect: '/',
  },
]

const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes,
})

/** 白名单：不需要登录即可访问的路径 */
const WHITE_LIST = ['/login']

router.beforeEach(async (to, _from, next) => {
  const auth = useAuthStore()

  // 页面刷新后若本地仍有 token，先通过 /auth/me 恢复会话
  if (!auth.hydrated) {
    await auth.restoreFromSession()
  }

  // 已登录用户访问登录页 → 跳到其落地页
  if (to.path === '/login' && auth.isLoggedIn) {
    next(auth.landingPath)
    return
  }

  // 白名单直接放行
  if (WHITE_LIST.includes(to.path)) {
    next()
    return
  }

  // 未登录 → 跳登录页，带 redirect
  if (!auth.isLoggedIn) {
    next({ path: '/login', query: { redirect: to.fullPath } })
    return
  }

  // 已登录：校验路由级权限（meta.perm）；超级管理员在 permCodes 中已动态拥有全部权限
  if(auth.userContext && to.redirectedFrom?.path === '/' && to.path !== auth.landingPath) {
    next({ path: auth.landingPath, query: to.query })
    return
  }
  if(to.meta.scopeManagement && !auth.canManageScope || to.meta.scopeContext && !auth.userContext) {
    next('/403')
    return
  }
  if (to.meta.navConfigManager) {
    const canEnter = auth.canManageNavigation
      || (!!to.meta.perm && auth.permCodes.has(to.meta.perm as string))
    if (!canEnter) {
      next('/403')
      return
    }
  } else if ((to.meta.platformAdminOnly && !auth.isSuperAdmin) || (to.meta.perm && !auth.permCodes.has(to.meta.perm as string))) {
    next('/403')
    return
  }

  if (to.meta.scopeManagement) await useWorkspaceStore().prepare(to.query)

  next()
})

router.afterEach((to) => {
  document.title = to.meta.title ? `${to.meta.title} | IAM统一权限` : 'IAM统一身份与权限管理'
})

// 任意请求返回 401：清理后回到登录页（带当前路径用于登录后跳回）
window.addEventListener('app:unauthorized', () => {
  const current = router.currentRoute.value
  if (current.path !== '/login') {
    router.replace({ path: '/login', query: { redirect: current.fullPath } })
  }
})

export default router
