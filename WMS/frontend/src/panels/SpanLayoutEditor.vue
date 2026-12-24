<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {saveDemo} from './steelDemo'
import {postPanel,type Place} from './board'
import {arrange,flows,type Layout} from './spanLayout'

const props=defineProps<{sandbox?:boolean;area:string;slots:Place[];layout:Layout;revision:number}>()
const emit=defineEmits<{cancel:[];saved:[]}>()
const count=ref(props.slots.length),columns=ref(props.layout.columns),flow=ref(props.layout.flow)
const busy=ref(false), error=ref('')
const minCount=computed(()=>Math.max(1,props.slots.length-props.layout.removable.length))
const valid=computed(()=>Number.isInteger(count.value)&&count.value>=minCount.value&&count.value<=60)
const removed=ref<string[]>([])
watch(count,n=>{
  removed.value=valid.value && n<props.slots.length?props.layout.removable.slice(n-props.slots.length):[]
})
const removing=computed(()=>valid.value && count.value<props.slots.length)
const complete=computed(()=>valid.value && (!removing.value || removed.value.length===props.slots.length-count.value))
const added=computed(()=>{
  if(!valid.value||count.value<=props.slots.length)return []
  const extra=count.value-props.slots.length
  const codes=props.layout.retired.slice(0,extra)
  let pos=Math.max(13,...props.slots.map(p=>p.pos),...codes.map(c=>Number(c.slice(3))))
  while(codes.length<extra)codes.push(props.area.slice(3)+'-'+(++pos))
  return codes
})
const preview=computed(()=>{
  const list=props.slots.map(p=>p.code).filter(c=>!removed.value.includes(c))
  return arrange(list.concat(added.value).sort(),columns.value,flow.value)
})
async function save(){
  if(!complete.value || busy.value)return
  busy.value=true
  error.value=''
  try{
    if(props.sandbox)saveDemo(props.area,{codes:preview.value,columns:columns.value,flow:flow.value})
    else await postPanel('layout',{area:props.area,count:count.value,columns:columns.value,flow:flow.value,
      remove:removed.value,revision:props.revision})
    emit('saved')
  }catch(e){error.value=(e as Error).message}
  finally{busy.value=false}
}
</script>

<template>
  <form class="layout-editor" @submit.prevent="save" aria-label="配置本跨货位">
    <fieldset :disabled="busy">
      <div class="layout-options">
        <div class="lab-line">
          <label>存放位数量<input type="number" v-model.number="count" :min="minCount" max="60" required /></label>
          <label>每行列数<select v-model.number="columns"><option v-for="n in 6" :value="n" :key="n">{{ n }} 列</option></select></label>
          <label>编号排列<select v-model="flow"><option v-for="(name,key) in flows" :value="key" :key="key">{{ name }}</option></select></label>
        </div>
        <div class="lab-hint">本跨可设 {{ minCount }}～60 位。更改排列不影响装填顺序。仅可撤下无业务关联的可用空位。</div>
        <div v-if="!valid" role="alert">请输入 {{ minCount }}～60 之间的整数。</div>
        <div v-if="removing" class="layout-remove">
          <span>选择撤下的空位（已选 {{ removed.length }} / {{ slots.length-count }}）</span>
          <div class="lab-line">
            <label v-for="code in layout.removable" :key="code"><input type="checkbox" v-model="removed" :value="code"/> {{ code }}</label>
          </div>
        </div>
        <div v-if="added.length" class="lab-hint">优先恢复撤下的货位。新位模拟限重 40,000 kg，跳过 11～13 号非存储位置。</div>
        <p v-if="error" role="alert">{{ error }}</p>
        <div class="lab-line">
          <button type="submit" class="save-layout" :disabled="!complete||busy">{{ busy?'保存中…':'保存布局' }}</button>
          <button type="button" class="lab-link" @click="emit('cancel')">取消</button>
        </div>
      </div>
      <div v-if="complete" class="layout-preview">
        <div>布局预览 · {{ Math.ceil(count/columns) }} 排 × {{ Math.min(columns,count) }} 列<span v-if="added.length">　绿色为新增或恢复</span></div>
        <div class="layout-cells" :style="{'--cols':Math.min(columns,count)}">
          <span v-for="code in preview" :key="code" :class="{added:added.includes(code)}">{{ code }}</span>
        </div>
      </div>
    </fieldset>
  </form>
</template>
