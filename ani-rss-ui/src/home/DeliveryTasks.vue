<template>
  <div class="filters">
    <el-input v-model="title" clearable placeholder="番剧或 hash"/>
    <el-input v-model="episode" clearable placeholder="集号"/>
    <el-input v-model="source" clearable placeholder="来源"/>
    <el-select v-model="stage" clearable placeholder="全部阶段">
      <el-option v-for="(name, key) in stages" :key="key" :label="name" :value="key"/>
    </el-select>
    <el-input v-model="error" clearable placeholder="错误或状态"/>
    <el-button :loading="busy" @click="load">刷新记录</el-button>
  </div>
  <p class="note">共 {{ filtered.length }} 条本地记录 · 上传成功仅代表上次回执，未检查网盘现状。</p>
  <el-alert v-if="failed" type="error" title="读取失败，请刷新后再操作" :closable="false"/>
  <el-scrollbar :height="mode === 'NORMAL' ? 'min(54vh, 570px)' : 'min(40vh, 480px)'">
    <el-empty v-if="!busy && !filtered.length && !failed" description="暂无匹配的任务"/>
    <details v-for="(task, index) in filtered" :key="task.kind + (task.id || index + ':' + task.title + ':' + task.episode)" class="task">
      <summary>
        <span class="stage">{{ stages[task.kind] }} {{ task.id ? '#' + task.id : '' }}</span>
        <span class="task-title">{{ task.title }} <b v-if="task.episode != null"> · S{{ task.season }} {{ task.type }} {{ task.episode }}</b></span>
        <span class="source">{{ task.source || '—' }}</span>
        <el-tag class="badge" :type="task.error ? 'warning' : task.status === 'SUCCEEDED' ? 'success' : 'info'">{{ status(task) }}</el-tag>
        <span v-if="task.error || task.reason" class="reason">{{ task.error || task.reason }}</span>
      </summary>
      <div class="content">
        <p v-if="task.sourceEpisode">来源集号 {{ task.sourceEpisode }}</p>
        <p v-if="task.hash">Hash {{ task.hash }}</p>
        <p v-if="task.kind === 'MESSAGE'">Server酱 · {{ events[task.target] || task.target }}</p>
        <p v-else-if="task.target">目标 {{ task.target }}</p>
        <p v-if="task.kind === 'COPY' && task.external">复制 ID {{ task.external }}</p>
        <p v-if="task.attempts != null">尝试 {{ task.attempts }} 次</p>
        <p v-if="task.next > 0 && task.status !== 'SUCCEEDED'">下次执行 {{ time(task.next) }}</p>
        <p v-if="task.succeeded">完成于 {{ time(task.succeeded) }}</p>
        <template v-if="task.file">
          <p>本地 {{ task.file.source }} · {{ task.file.size }} 字节</p>
          <p>清理 · {{ cleanupText(task.file, task.ani, mode) }}</p>
        </template>
        <p v-if="task.kind === 'REVIEW'">请在订阅的逐集进度中处理。历史确认只计入追番进度。</p>
        <p v-if="task.kind === 'COPY' && task.status === 'UNKNOWN' && !permitted(task)">
          请在网盘网页核对该文件。为避免重复复制，当前不能重新提交。
        </p>
        <p v-if="task.action === 'resendMessage'">请确认已启用该订阅的通知和对应事件。重发可能重复送达，不会触发上传。</p>
        <p v-if="task.action === 'retryUpload'">请先排除上面的原因。仅重新提交该文件，沿用原目标。</p>
        <p v-if="task.status === 'FAILED'">请先核对是否部分写入。确认无残留后，可从逐集进度处理。</p>
        <div class="tools">
          <el-button v-if="permitted(task)" type="primary" :disabled="locked || mode !== 'NORMAL'" @click="resume(task)">
            {{ actions[task.action] }}
          </el-button>
          <el-button v-if="canConfirm(task)" type="warning" :disabled="!decidable" @click="decide(task, 'CONFIRM_UPLOADED')">
            确认该文件已上传
          </el-button>
          <el-button v-if="task.file && (!task.file.status || task.file.status === 'READY')"
                     :disabled="!decidable" @click="decide(task, 'HOLD')">人工保留</el-button>
          <el-button v-if="task.id" :disabled="mode !== 'NORMAL'" @click="emit('logs', task.id)">任务日志</el-button>
        </div>
      </div>
    </details>
  </el-scrollbar>
</template>

<script setup>
import {ref, computed, onMounted, onUnmounted} from 'vue'
import {ElMessage, ElMessageBox} from 'element-plus'
import * as http from '@/js/http.js'
import {events} from '@/js/config.js'
import {actions, stages, status, permitted, canConfirm, cleanupText, retentionHours, taskRows} from '@/js/tasks.js'

const props = defineProps(['mode'])
const emit = defineEmits(['logs'])
const rows = ref([]), busy = ref(false), failed = ref(false)
const locked = computed(() => busy.value || failed.value)
const decidable = computed(() => !locked.value && ['NORMAL','MANUAL'].includes(props.mode))
const title = ref(''), episode = ref(''), source = ref(''), stage = ref(''), error = ref('')
let refreshTimer
const time = value => new Date(value).toLocaleString()
const filtered = computed(() => rows.value.filter(row =>
    (!stage.value || row.kind === stage.value) &&
    (!episode.value || Number(row.episode) === Number(episode.value)) &&
    [row.title, row.hash].join(' ').toLowerCase().includes(title.value.trim().toLowerCase()) &&
    [row.source, row.sourceId].join(' ').includes(source.value.trim()) &&
    [row.error, row.reason, status(row)].join(' ').includes(error.value.trim())))

async function read() {
  try {
    const [tasks, files, history, subscriptions] = await Promise.all([
      http.deliveryTasks(), http.recoveryFiles(), http.recoveryHistory(), http.listAni()
    ])
    rows.value = taskRows(tasks.data, files.data, history.data, subscriptions.data)
    failed.value = false
  } catch {
    failed.value = true
  }
}
async function load() {
  if (busy.value) return
  busy.value = true
  try { await read() } finally { busy.value = false }
}

async function run(submit) {
  busy.value = true
  try {
    const result = await submit()
    ElMessage.success(result.message)
  } catch {
    ElMessage.warning('操作未确认，请核对最新记录')
  } finally {
    await read()
    busy.value = false
  }
}
async function resume(task) {
  if (locked.value || props.mode !== 'NORMAL' || !permitted(task)) return
  await run(() => http[task.action](task.hash, task.id, task.subscription))
}

async function decide(task, action) {
  const file = task.file
  if (!decidable.value || !file) return
  const confirm = action === 'CONFIRM_UPLOADED'
  if (confirm ? !canConfirm(task) : file.status && file.status !== 'READY') return
  const hours = retentionHours(task.ani)
  const earliest = time(Date.now() + hours * 3600000)
  const description = confirm
      ? '请先在网盘网页核对文件与目标。此确认可替代上传回执。本集全部文件确认后至少保留 ' + hours +
        ' 小时，预计最早 ' + earliest + ' 清理。人工保留、清理关闭或暂停期间不会删除。'
      : '仅阻止该文件自动清理，不会取消上传。当前没有解除人工保留的入口。'
  busy.value = true
  try {
    await ElMessageBox.confirm([file.source, file.destination, description].join('\n'),
        confirm ? '确认该文件已上传？' : '人工保留此文件？',
        {type: 'warning', customClass: 'file-confirm', confirmButtonText: confirm ? '已核对，确认上传' : '确认保留'})
  } catch {
    busy.value = false
    return
  }
  await run(() => http.recoveryDecision({copy: file.copy, identity: file.identity, destination: file.destination, action}))
}
onMounted(load)
onMounted(() => { refreshTimer = setInterval(() => { if (!busy.value) read() }, 5000) })
onUnmounted(() => clearInterval(refreshTimer))
</script>

<style scoped>
.filters, .tools { display: flex; flex-wrap: wrap; gap: 8px; }
.filters > :not(button) { flex: 1 1 110px; }
.tools .el-button { margin: 0; }
.note { font-size: 13px; margin: 12px 0; color: var(--el-text-color-secondary); }
.task { border-top: 1px solid var(--el-border-color); overflow-wrap: anywhere; }
summary { display: grid; grid-template-columns: 12px 96px 1fr 140px 95px; align-items: center; gap: 8px; padding: 14px 4px; }
summary::before { content: '›'; font-size: 20px; color: var(--el-color-primary); }
details[open] summary::before { transform: rotate(90deg); }
.source, b, .stage { font-size: 13px; color: var(--el-text-color-regular); font-weight: 400; }
.reason { grid-column: 3 / -1; font-size: 13px; color: var(--el-color-warning-dark-2); }
.content { padding: 14px; line-height: 1.8; border-radius: 10px; background: var(--el-fill-color-light); margin-bottom: 10px; }
.tools { margin-top: 10px; }
:global(.file-confirm .el-message-box__message) { white-space: pre-line; overflow-wrap: anywhere; }
@media (max-width: 650px) {
  summary { grid-template-columns: 10px 1fr auto; }
  summary .task-title, .reason { grid-column: 2 / -1; }
  .source { grid-column: 2 / -1; }
  .badge { grid-column: 3; grid-row: 1; }
}
</style>
