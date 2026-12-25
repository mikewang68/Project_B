import { useAuthStore } from '@/stores/auth'
import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { dtsAlertQuery, takeDtsAlertReturn } from './dtsAlertReturn'

const OverviewView = () => import('@/views/OverviewView.vue')
const PersonnelLocationView = () => import('@/views/PersonnelLocationView.vue')
const FenceManagementView = () => import('@/views/FenceManagementView.vue')
const CollisionOverviewView = () => import('@/views/CollisionOverviewView.vue')
const AiReviewView = () => import('@/views/AiReviewView.vue')
const AiModelManagementView = () => import('@/views/AiModelManagementView.vue')
const AlertCenterView = () => import('@/views/AlertCenterView.vue')
const AnalyticsView = () => import('@/views/AnalyticsView.vue')
const RuleConfigView = () => import('@/views/RuleConfigView.vue')
const OperationsView = () => import('@/views/OperationsView.vue')
const InterlockWorkbenchView = () => import('@/views/InterlockWorkbenchView.vue')
const SafetyScreenView = () => import('@/views/SafetyScreenView.vue')
const MobileLayout = () => import('@/components/mobile/MobileLayout.vue')
const MobileHomeView = () => import('@/views/mobile/MobileHomeView.vue')
const MobileAlertsView = () => import('@/views/mobile/MobileAlertsView.vue')
const MobileAlertDetailView = () => import('@/views/mobile/MobileAlertDetailView.vue')
const MobileHazardReportView = () => import('@/views/mobile/MobileHazardReportView.vue')

const routes: RouteRecordRaw[] = [
  {path:'/forbidden',component:()=>import('@/views/ForbiddenView.vue')},
  { path: '/', redirect: '/overview' },
  {
    path: '/overview',
    name: 'overview',
    component: OverviewView,
    meta: { title: '安全态势', subtitle: '掌握现场风险、告警与作业运行状态' },
  },
  {
    path: '/people', name: 'people', component: PersonnelLocationView,
    meta: { title: '人员定位', subtitle: '实时掌握作业人员位置、手环状态与区域安全情况' },
  },
  {
    path: '/fences', name: 'fences', component: FenceManagementView,
    meta: { title: '电子围栏', subtitle: '配置人员作业区域、危险区域及临时安全边界' },
  },
  {
    path: '/devices', name: 'devices', component: CollisionOverviewView,
    meta: { title: '设备防碰撞', subtitle: '实时监测设备间距、运行趋势与碰撞风险' },
  },
  {
    path: '/ai', name: 'ai-review', component: AiReviewView,
    meta: { title: 'AI违规识别', subtitle: '集中复核现场 AI 识别事件与安全证据' },
  },
  {
    path: '/ai/models', name: 'ai-models', component: AiModelManagementView,
    meta: { title: 'AI模型管理', subtitle: '工业视觉AI模型选用、参数调优与在线识别体验' },
  },
  {
    path: '/alarms', name: 'alert-center', component: AlertCenterView,
    meta: { title: '告警中心', subtitle: '统一管理人员、设备、AI与系统安全事件' },
  },
  { path: '/safety/alerts', redirect: '/alarms' },
  {
    path: '/analytics', name: 'analytics', component: AnalyticsView,
    meta: { title: '统计分析', subtitle: '分析安全风险趋势、重点区域与告警处置效率' },
  },
  {
    path: '/rules', name: 'rules', component: RuleConfigView,
    meta: { title: '规则配置', subtitle: '统一管理安全判定、告警升级与设备联动策略' },
  },
  {
    path: '/operations', name: 'operations', component: OperationsView,
    meta: { title: '运维监控', subtitle: '实时监控平台服务、边缘节点、感知设备与关键接口运行状态' },
  },
  { path: '/operations/audit-logs', name: 'audit-log-ledger', component: () => import('@/views/AuditLogView.vue'),
    meta: { title: '审计日志台账', subtitle: '按操作人、设备与时间段检索操作日志并导出核验' } },
  { path: '/operations/task-review', name: 'task-review', component: () => import('@/views/TaskReviewView.vue'),
    meta: { title: '任务主线复盘', subtitle: '以工单号（TaskID）串起任务、工序、告警与操作日志的只读回放' } },
  { path: '/operations/interlock-nodes', name: 'interlock-node-monitor', component: () => import('@/views/SixLayerInterlockMonitorView.vue'),
    meta: { title: '六层联锁监视', subtitle: '六层安全联锁节点在线状态监视、异常告警与留痕（只读边界）' } },
  { path: '/operations/interlocks', name: 'interlock-workbench', component: InterlockWorkbenchView,
    meta: { title: '工单联锁工作台' } },
  {
    // 安全大屏：独立全屏页面，不套管理端外壳
    path: '/safety-screen', name: 'safety-screen', component: SafetyScreenView,
    meta: { standalone: true, title: '安全态势中心' },
  },
  {
    // 移动端告警处置：独立手机端页面
    path: '/mobile',
    component: MobileLayout,
    meta: { standalone: true },
    redirect: '/mobile/home',
    children: [
      { path: 'home', name: 'mobile-home', component: MobileHomeView },
      { path: 'alerts', name: 'mobile-alerts', component: MobileAlertsView },
      { path: 'alert/:id', name: 'mobile-alert-detail', component: MobileAlertDetailView },
      { path: 'hazards', name: 'mobile-hazards', component: MobileHazardReportView },
    ],
  },
  { path: '/:pathMatch(.*)*', redirect: '/overview' },
]

export function createAppRouter(){
const router=createRouter({ history: createWebHistory(), routes })
router.beforeEach(async to=>{
  const auth=useAuthStore()
  const path=to.path.replace(/\/+$/,'')||'/'
  const originalAlert = path === '/alarms' ? dtsAlertQuery(to.query) : undefined
  const forbidden = (query?: Record<string, string>) => ({ path: '/forbidden', query: query ?? {} })
  // 常规导航使用缓存会话；会话失效由 401 事件与 App.vue 的定时刷新负责感知，
  // 避免每次路由切换都阻塞在 /auth/me 上。
  if (!await auth.ensureLoaded()) return path === '/forbidden' ? true : forbidden(originalAlert)
  if (path === '/forbidden') return true

  // IAM returns to the registered page. Restore only the alert query in this tab.
  const pending = path === '/alarms' ? takeDtsAlertReturn() : undefined
  const restored = to.query.eventId == null ? pending : undefined
  if (!auth.canPage(path)) return forbidden(originalAlert ?? restored)
  if (restored) return { path: '/alarms', query: { ...to.query, ...restored }, replace: true }
  return true
})
return router
}
export default createAppRouter()
