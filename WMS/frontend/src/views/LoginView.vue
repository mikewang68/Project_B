<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import { ApiError } from '@/api/http'
import { useAuthStore } from '@/stores/auth'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const formRef = ref<FormInstance>()
const submitting = ref(false)
// This public hint is opt-in for lab demos. Never commit a real password here.
const demoLoginHint = import.meta.env.VITE_DEMO_LOGIN_HINT?.trim()
const joint = import.meta.env.VITE_WMS_JOINT === '1'
const shared = import.meta.env.VITE_WMS_SHARED === '1'
const ssoStartHref = computed(() => {
  const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : ''
  const page = /^\/(silos|spans|inventory)(\?|$)/.test(redirect) ? 'WMS:inventory' : 'WMS:dashboard'
  return `/sso/start?page=${encodeURIComponent(page)}`
})
const lab = !joint && !!import.meta.env.VITE_PANEL_LOCAL_PASSWORD && import.meta.env.VITE_PANEL_LAB === '1' && ['localhost','127.0.0.1'].includes(location.hostname)
const form = reactive({ company: lab || joint ? 'LAB' : 'default', username: joint ? '' : lab ? 'operator' : 'admin', password: '' })
async function enter(target: string, username = 'operator') {
  if (!lab || submitting.value) return
  submitting.value = true
  try {
    await auth.signIn({ company:'LAB', username, password:(import.meta.env.VITE_PANEL_LOCAL_PASSWORD || '') })
    await router.replace(target)
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '无法登录本机演示库')
  } finally { submitting.value = false }
}
const rules: FormRules = {
  company: [{ required: true, message: '请输入公司代码', trigger: 'blur' }],
  username: [{ required: true, message: '请输入账号', trigger: 'blur' }],
  password: [{ required: true, message: '请输入密码', trigger: 'blur' }],
}

async function submit(): Promise<void> {
  if (!(await formRef.value?.validate().catch(() => false))) return
  submitting.value = true
  try {
    await auth.signIn(form)
    ElMessage.success('登录成功')
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/'
    await router.replace(redirect)
  } catch (reason) {
    ElMessage.error(reason instanceof ApiError ? reason.message : '登录失败，请稍后重试')
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <main class="login-page">
    <section v-if="lab" class="login-intro lab-intro">
      <div class="login-brand"><span>W</span><strong>装卸区仓储系统</strong></div>
      <p class="eyebrow">WMS · 本机演示</p>
      <h1>仓储作业看板</h1>
      <p>选择一个入口，以本机操作员身份登录。</p>
      <div style="display:flex;flex-wrap:wrap;gap:12px;margin-top:26px">
        <el-button size="large" :loading="submitting" @click="enter('/silos')">筒仓管理 →</el-button>
        <el-button size="large" :loading="submitting" @click="enter('/spans')">钢材跨位 →</el-button>
        <el-button size="large" plain :disabled="submitting" @click="enter(route.query.redirect === '/spans' ? '/spans' : '/silos','auditor')">只读体验</el-button>
      </div>
    </section>
    <section v-else class="login-intro">
      <div class="login-brand"><span>W</span><strong>仓储管理系统</strong></div>
      <p class="eyebrow">WAREHOUSE MANAGEMENT</p>
      <h1>让仓储作业清晰、可靠、可追踪</h1>
      <p>统一管理基础资料、库存、入出库、财务统计与数据交换，核心业务已完成重构。</p>
      <ul><li>公司、仓库、货主三级业务上下文</li><li>服务端 Session 与细粒度权限校验</li><li>openGauss 持久化与可重复迁移</li></ul>
    </section>
    <section class="login-card" aria-labelledby="login-title">
      <div><p class="eyebrow">欢迎回来</p><h2 id="login-title">登录仓储管理系统</h2><p class="login-help">请输入公司、账号和密码</p></div>
      <el-form ref="formRef" :model="form" :rules="rules" label-position="top" @submit.prevent="submit">
        <el-form-item label="公司代码" prop="company"><el-input v-model="form.company" autocomplete="organization" placeholder="例如：default" /></el-form-item>
        <el-form-item label="账号" prop="username"><el-input v-model="form.username" autocomplete="username" placeholder="用户名或手机号" /></el-form-item>
        <el-form-item label="密码" prop="password"><el-input v-model="form.password" type="password" autocomplete="current-password" show-password placeholder="请输入密码" @keyup.enter="submit" /></el-form-item>
        <el-button type="primary" native-type="submit" :loading="submitting" class="login-submit">登录</el-button>
      </el-form>
      <el-button v-if="shared" tag="a" :href="ssoStartHref" plain class="login-submit sso-portal-btn">统一门户登录（SSO）</el-button>
      <el-alert :title="demoLoginHint || '请使用管理员分配的账号和密码。'" type="info" :closable="false" show-icon />
    </section>
  </main>
</template>

<style scoped>
.lab-intro .el-button{margin-left:0}
.sso-portal-btn{margin-left:0;margin-top:10px;text-decoration:none}
@media(max-width:700px){
  .login-page .lab-intro{display:flex;padding:24px}
  .lab-intro .login-brand{margin-bottom:22px}
  .lab-intro h1{font-size:26px}
}
</style>
