<script setup lang="ts">
import { computed, shallowRef, watch } from 'vue'
import { ElDialog } from 'element-plus/es'
import { WarningFilled } from '@element-plus/icons-vue'
import EdgeSyncPanel from './EdgeSyncPanel.vue'
import type { SafetyRule } from '@/types/rule'

const open = defineModel<boolean>({ required: true })
const props = defineProps<{
  rule: SafetyRule | undefined
  mode: 'publish' | 'redeliver'
  run: (rule: SafetyRule) => Promise<SafetyRule>
}>()

const stage = shallowRef<'confirm' | 'syncing' | 'done'>('confirm')
const acknowledged = shallowRef(false)
const result = shallowRef<SafetyRule>()
const errorMessage = shallowRef('')
const operation = computed(() => props.mode === 'redeliver' ? '重新下发' : '发布规则')
const statusText = computed(() => {
  if (stage.value === 'syncing') return '正在等待节点回执…'
  const saved = result.value
  if (!saved) return ''
  const synced = saved.edgeNodes.filter(node => node.state === 'synced' && node.version === saved.platformVersion).length
  return `${synced} / ${saved.edgeNodes.length} 节点已同步，规则${saved.status}`
})

watch(open, (shown) => {
  if (!shown) return
  stage.value = 'confirm'
  acknowledged.value = false
  result.value = undefined
  errorMessage.value = ''
})

async function startPublish(): Promise<void> {
  if (!props.rule || stage.value !== 'confirm') return
  stage.value = 'syncing'
  errorMessage.value = ''
  try {
    result.value = await props.run(props.rule)
    stage.value = 'done'
  } catch (error) {
    errorMessage.value = error instanceof Error ? error.message : '规则下发请求失败'
    stage.value = 'confirm'
  }
}
</script>

<template>
  <ElDialog v-model="open" width="520px" class="rule-publish-dialog" :show-close="false"
    :close-on-click-modal="stage !== 'syncing'" :close-on-press-escape="stage !== 'syncing'">
    <template #header>
      <div class="rule-dialog-heading"><span>RULE PUBLISH</span>
        <h2>{{ stage === 'confirm' ? operation : '边缘节点下发' }}</h2></div>
    </template>

    <template v-if="rule">
      <div v-if="stage === 'confirm'" class="publish-confirm">
        <dl class="publish-info">
          <div><dt>规则名称</dt><dd>{{ rule.name }}</dd></div>
          <div><dt>发布版本</dt><dd class="mono">{{ rule.platformVersion }}</dd></div>
          <div><dt>适用区域</dt><dd>{{ rule.areas.join('、') }}</dd></div>
          <div><dt>下发节点</dt><dd class="mono">{{ rule.edgeNodes.map((n) => n.node).join('  ') }}</dd></div>
        </dl>
        <div v-if="rule.highRisk" class="publish-highrisk">
          <el-icon><WarningFilled /></el-icon>
          <div>
            <b>高危安全参数确认</b>
            <p>该修改涉及高危安全参数，发布后将影响现场设备联动。</p>
            <label class="publish-ack"><input v-model="acknowledged" type="checkbox" />我已评估现场影响，确认发布</label>
          </div>
        </div>
      </div>

      <EdgeSyncPanel v-if="result" :nodes="result.edgeNodes" :platform-version="result.platformVersion" />
    </template>
    <div role="status">{{ statusText }}</div>
    <div role="alert" class="publish-error">{{ errorMessage }}</div>

    <template #footer>
      <template v-if="stage === 'confirm'">
        <button type="button" class="rule-btn ghost" @click="open = false">取消</button>
        <button v-permission="'safety:module:rule:execute'" type="button" class="rule-btn primary" :disabled="rule?.highRisk && !acknowledged" @click="startPublish">确认发布</button>
      </template>
      <template v-else-if="stage === 'syncing'">
        <button type="button" class="rule-btn ghost" disabled>下发中…</button>
      </template>
      <template v-else>
        <button type="button" class="rule-btn primary" @click="open = false">完成</button>
      </template>
    </template>
  </ElDialog>
</template>
