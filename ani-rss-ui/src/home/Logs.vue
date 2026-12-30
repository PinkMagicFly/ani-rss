<template>
  <el-dialog v-model="open" append-to-body width="min(1060px, 96vw)" title="日志">
    <div class="tools">
      <el-select v-model="stage" clearable placeholder="全部阶段">
        <el-option v-for="name in ['RSS', '下载', '上传', '清理', '消息', '其他']" :key="name" :value="name"/>
      </el-select>
      <el-select v-model="level" clearable placeholder="全部级别">
        <el-option v-for="name in ['INFO', 'WARN', 'ERROR', 'DEBUG']" :key="name" :value="name"/>
      </el-select>
      <el-input v-model="task" placeholder="任务 ID" clearable @keyup.enter="load" @clear="load"/>
      <el-input v-model="query" placeholder="筛选内容" clearable/>
      <el-button @click="load" :loading="busy" type="primary">查询</el-button>
      <el-button @click="download" :disabled="!filtered.length">导出筛选结果</el-button>
      <el-popconfirm title="清空内存中的运行日志？任务历史仍会保留。" @confirm="clear">
        <template #reference><el-button :disabled="busy || !!active">清空</el-button></template>
      </el-popconfirm>
    </div>
    <p class="note">{{ active ? '任务 #' + active + ' · 最近 200 次状态变更，最新在前' : '本地运行日志 · 填入任务 ID 查询该任务的状态变更' }}</p>
    <el-scrollbar height="min(52vh, 520px)">
      <el-empty v-if="!filtered.length && !busy" description="暂无匹配日志"/>
      <div v-for="(entry, index) in filtered" :key="index" class="row">
        <el-tag size="small" :type="entry.outcome === '来源失败' || entry.level === 'ERROR' ? 'danger' : 'info'">
          {{ entry.stage }} {{ entry.outcome }}
        </el-tag>
        <span>{{ entry.text }}</span>
      </div>
    </el-scrollbar>
  </el-dialog>
</template>
<script setup>
import {ref, computed} from 'vue'
import {ElMessage} from 'element-plus'
import * as http from '@/js/http.js'
import {logEntry} from '@/js/logs.js'

const open = ref(false), busy = ref(false), entries = ref([])
const query = ref(''), task = ref(''), active = ref(''), stage = ref(''), level = ref('')
const filtered = computed(() => entries.value.filter(entry => (!stage.value || entry.stage === stage.value)
    && (!level.value || level.value === entry.level) && (entry.outcome + entry.text).includes(query.value.trim())))

function show(id) {
  stage.value = level.value = query.value = ''
  task.value = id ? String(id) : ''
  entries.value = []
  open.value = true
  load()
}
let sequence = 0
async function load() {
  const id = task.value.trim()
  if (id && !/^\d+$/.test(id)) return ElMessage.warning('任务 ID 应为数字')
  const request = ++sequence
  busy.value = true
  try {
    const {data} = await http.logs(id)
    if (request !== sequence) return
    active.value = id
    entries.value = data.map(logEntry)
    if (!id) entries.value.reverse()
  } catch {
    ElMessage.warning('读取日志失败')
  } finally {
    if (request === sequence) busy.value = false
  }
}
async function clear() {
  if (busy.value || active.value) return
  busy.value = true
  try {
    await http.clearLogs()
    entries.value = []
  } catch {
    ElMessage.warning('清空失败')
  } finally {
    busy.value = false
  }
}
function download() {
  const link = document.createElement('a')
  link.href = URL.createObjectURL(new Blob([filtered.value.map(e => e.text).join('\n')], {type: 'text/plain'}))
  link.download = 'ani-rss.log'
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 1000)
}
defineExpose({show})
</script>

<style scoped>
.tools, .row { display: flex; gap: 8px; flex-wrap: wrap; }
.tools > :not(button) { flex: 1 1 110px; }
.tools button { margin: 0; }
.row { padding: 10px; font-size: 13px; line-height: 1.65; border-bottom: 1px solid var(--el-border-color); }
.row > span:last-child { font-family: monospace, "PingFang SC", sans-serif; flex: 1 1 200px; overflow-wrap: anywhere; }
.note { margin: 12px 0; }
</style>
