<template>
  <div v-if="status && (pending.ids.length || pending.retired.length)" class="notice">
    <el-button v-if="pending.ids.length" type="warning" plain @click="review">核对并续办删除（{{ pending.ids.length }}）</el-button>
    <template v-else>
      <el-button v-for="id in pending.retired" :key="id" link type="warning"
                 @click="show([{id, title: '旧版退役记录 ' + id}])">核对旧版退役记录 {{ id }}</el-button>
    </template>
  </div>
  <el-dialog v-model="visible" align-center width="min(480px, 94vw)" append-to-body
             :title="resume ? '续办已确认的删除' : '永久删除订阅'" :show-close="!busy"
             :close-on-click-modal="false" :close-on-press-escape="!busy" @close="cancel">
    <div class="details" aria-live="polite">
      <p>{{ label }}</p>
      <p v-if="busy">{{ submitting ? '正在核对执行结果，请稍候…' : '正在核对 qB 和本地文件…' }}</p>
      <template v-if="plan">
        <p v-if="resume">已确认 {{ plan.ids.length }} 个订阅，当前阶段 {{ phase[plan.phase] }}。仅继续未完成项。</p>
        <template v-else>
          <p>{{ plan.ids.length }} 个订阅 · {{ plan.tasks }} 个 qB 任务 · {{ plan.files }} 个本地文件</p>
          <p>预计释放 {{ size(plan.bytes) }}，其中 {{ plan.risk }} 个已登记文件没有上传成功回执。</p>
          <details v-if="plan.protectedFiles.length"><summary>保留的同目录样本</summary>
            <p v-for="path in plan.protectedFiles" :key="path">{{ path }}</p>
          </details>
          <p v-for="reason in plan.conflicts" :key="reason" class="danger">{{ reason }}</p>
        </template>
        <p class="danger">将永久移除关联记录、应用备份中的对应内容、下载任务及专属文件，包括未上传、未下完、做种中和人工保留的文件。无法撤销。</p>
        <p>网盘文件保持原状。独立快照和外部日志需另行复核。只想暂停追番请使用停订。</p>
      </template>
      <p v-for="row in results" :key="row.id">{{ row.id }} · {{ row.detail }}</p>
    </div>
    <template #footer>
      <el-button :disabled="busy" @click="cancel">{{ resume || results.length ? '关闭' : '取消' }}</el-button>
      <el-button v-if="results.length" @click="review">重新核对</el-button>
      <el-button v-else type="danger" :disabled="!canConfirm" :loading="submitting" @click="confirm">
        {{ resume ? '继续删除' : '确认永久删除' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import {ref, computed, onMounted} from 'vue'
import {ElMessage} from 'element-plus'
import * as http from '@/js/http.js'

const props = defineProps({status: Boolean})
const phase = {QB: '移除 qB 任务', FILES: '核对文件', COPIES: '处理历史副本', STATE: '清理状态库', JSON: '更新订阅'}
const pending = ref({ids: [], retired: []})
const visible = ref(false), busy = ref(false), submitting = ref(false), resume = ref(false)
const label = ref(''), plan = ref(null), results = ref([])
const canConfirm = computed(() => !busy.value && !!plan.value?.confirmation && !plan.value.conflicts?.length)
const size = bytes => bytes < 1024 ? bytes + ' B' : (bytes / 1048576).toFixed(2) + ' MiB'
let selected = []
async function refresh() {
  pending.value = (await http.pendingDeletion()).data
}
onMounted(() => { if (props.status) refresh() })

function cancel() {
  if (busy.value) return
  visible.value = false
  plan.value = null
  selected = []
  label.value = ''
  results.value = []
}
async function show(items) {
  if (!items.length) return ElMessage.error('未选择订阅')
  if (busy.value) return
  selected = items
  visible.value = true
  plan.value = null
  results.value = []
  busy.value = true
  try {
    await refresh()
    resume.value = !!pending.value.ids.length
    label.value = resume.value ? pending.value.ids.join('、') :
      items.map(a => a.title + (a.ova ? ' OVA' : a.season ? ' 第' + a.season + '季' : '')).join('、')
    plan.value = resume.value ? pending.value : (await http.previewDeletion(items.map(a => a.id))).data
  } finally { busy.value = false }
}
function review() {
  return show(selected.length ? selected : pending.value.ids.map(id => ({id, title: id})))
}
async function confirm() {
  if (!canConfirm.value) return
  busy.value = submitting.value = true
  try {
    const {ids, confirmation} = plan.value
    const {data} = await http.deleteAni(ids, confirmation, resume.value)
    if (data.length === ids.length && data.every(row => row.status === 'DONE')) {
      window.alert('应用侧删除已完成。独立快照和外部日志仍需复核。')
      window.location.reload()
      return
    }
    results.value = data
    await refresh()
  } catch {
    results.value = [{detail: '未确认完成，请重新核对。'}]
  } finally {
    plan.value = null
    busy.value = submitting.value = false
  }
}
defineExpose({show})
</script>

<style scoped>
.details { max-height: 58vh; overflow: auto; overflow-wrap: anywhere; line-height: 1.65; }
.details p { margin: 0 0 10px; }
.danger { color: var(--el-color-danger); }
.notice { padding: 8px 16px; }
</style>
