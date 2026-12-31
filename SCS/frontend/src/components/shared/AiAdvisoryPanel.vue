<script setup lang="ts">
import { computed, shallowRef, watch } from 'vue'
import { aiAssistantApi, type AiAdvisoryResponse } from '@/api/aiAssistant'
import { ApiError } from '@/api/http'

const DEFAULT_DISCLAIMER = 'AI 辅助分析建议，仅供参考，不参与联锁判定或设备控制'

const props = withDefaults(
  defineProps<{
    targetType: 'alert' | 'ai-event' | 'task'
    targetId: string
    title?: string
    buttonLabel?: string
  }>(),
  {
    title: 'AI 智能辅助建议',
    buttonLabel: '生成 AI 建议',
  },
)

const loading = shallowRef(false)
const requestError = shallowRef('')
const result = shallowRef<AiAdvisoryResponse | undefined>(undefined)
let requestSeq = 0

watch(
  () => [props.targetType, props.targetId] as const,
  () => {
    requestSeq += 1
    loading.value = false
    requestError.value = ''
    result.value = undefined
  },
)

const disclaimerText = computed(() => result.value?.disclaimer || DEFAULT_DISCLAIMER)

const modelMeta = computed(() => {
  const res = result.value
  if (!res) return ''
  const parts: string[] = []
  if (res.model) parts.push(res.model)
  if (typeof res.configVersion === 'number' && res.configVersion > 0) parts.push(`v${res.configVersion}`)
  if (typeof res.latencyMs === 'number' && res.latencyMs >= 0) parts.push(`${res.latencyMs}ms`)
  return parts.join(' · ')
})

const triggerText = computed(() => {
  if (loading.value) return '分析中…'
  return result.value ? '重新生成' : props.buttonLabel
})

async function generate(): Promise<void> {
  const id = props.targetId.trim()
  if (!id || loading.value) return
  const token = ++requestSeq
  loading.value = true
  requestError.value = ''
  try {
    let response: AiAdvisoryResponse
    if (props.targetType === 'alert') {
      response = await aiAssistantApi.alertAdvice(id)
    } else if (props.targetType === 'ai-event') {
      response = await aiAssistantApi.aiEventAdvice(id)
    } else {
      response = await aiAssistantApi.taskSummary(id)
    }
    if (token !== requestSeq) return
    result.value = response
  } catch (cause) {
    if (token !== requestSeq) return
    requestError.value = cause instanceof ApiError ? cause.message : 'AI 辅助分析请求失败，请稍后重试'
  } finally {
    if (token === requestSeq) {
      loading.value = false
    }
  }
}
</script>

<template>
  <section class="ai-advisory-panel" aria-label="AI 只读辅助分析">
    <div class="ai-advisory-panel__head">
      <div class="ai-advisory-panel__title-group">
        <h4 class="ai-advisory-panel__title">{{ title }}</h4>
        <span class="ai-advisory-panel__badge">只读辅助</span>
        <span v-if="modelMeta" class="ai-advisory-panel__meta">{{ modelMeta }}</span>
      </div>
      <button
        type="button"
        class="ai-advisory-panel__btn"
        :disabled="loading || !targetId.trim()"
        @click="generate"
      >
        {{ triggerText }}
      </button>
    </div>

    <p class="ai-advisory-panel__disclaimer">{{ disclaimerText }}</p>

    <div v-if="requestError" class="ai-advisory-panel__notice ai-advisory-panel__notice--error" role="alert">
      <span>{{ requestError }}</span>
    </div>

    <div v-else-if="result && result.status !== 'SUCCESS'" class="ai-advisory-panel__notice ai-advisory-panel__notice--muted">
      <span>{{ result.errorMessage || '当前暂未启用平台大模型或服务暂不可用，不影响主业务处置。' }}</span>
    </div>

    <div v-else-if="result && result.status === 'SUCCESS'" class="ai-advisory-panel__body">
      <p v-if="result.summary" class="ai-advisory-panel__summary">{{ result.summary }}</p>
      <ol v-if="result.recommendations.length" class="ai-advisory-panel__list">
        <li v-for="(item, idx) in result.recommendations" :key="`${idx}-${item}`">{{ item }}</li>
      </ol>
    </div>
  </section>
</template>

<style scoped>
.ai-advisory-panel {
  border: 1px solid var(--color-border);
  border-radius: var(--radius-card);
  background: var(--app-surface-secondary);
  padding: 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.ai-advisory-panel__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}

.ai-advisory-panel__title-group {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  min-width: 0;
}

.ai-advisory-panel__title {
  margin: 0;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--color-text);
}

.ai-advisory-panel__badge {
  font-size: 11px;
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--color-primary-soft);
  color: var(--color-primary);
  white-space: nowrap;
}

.ai-advisory-panel__meta {
  font-size: 11.5px;
  color: var(--color-text-tertiary);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.ai-advisory-panel__btn {
  height: 28px;
  padding: 0 12px;
  border-radius: var(--radius-button);
  border: 1px solid var(--color-primary);
  background: #fff;
  color: var(--color-primary);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  white-space: nowrap;
  transition: background var(--app-transition), color var(--app-transition);
}

.ai-advisory-panel__btn:hover:not(:disabled) {
  background: var(--color-primary);
  color: #fff;
}

.ai-advisory-panel__btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.ai-advisory-panel__disclaimer {
  margin: 0;
  font-size: 11.5px;
  color: var(--color-text-secondary);
}

.ai-advisory-panel__notice {
  font-size: 12px;
  padding: 8px 10px;
  border-radius: var(--radius-button);
}

.ai-advisory-panel__notice--muted {
  background: #fff;
  border: 1px dashed var(--color-border);
  color: var(--color-text-secondary);
}

.ai-advisory-panel__notice--error {
  background: var(--color-danger-soft);
  color: var(--color-danger);
}

.ai-advisory-panel__body {
  background: #fff;
  border: 1px solid var(--color-divider);
  border-radius: var(--radius-button);
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.ai-advisory-panel__summary {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--color-text);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.ai-advisory-panel__list {
  margin: 0;
  padding-left: 18px;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--color-text-secondary);
  display: flex;
  flex-direction: column;
  gap: 4px;
}
</style>
