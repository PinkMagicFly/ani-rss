<template>
  <div class="task-header">
    <el-text size="small">只显示本地记录</el-text>
    <el-button text type="primary" :loading="busy" @click="load">刷新</el-button>
  </div>
  <el-scrollbar height="460px">
    <el-empty v-if="!busy && !rows.length" description="暂无上传或消息记录"/>
    <el-card v-for="task in rows" :key="task.id" shadow="never" class="task">
      <div class="task-header">
        <strong>{{ kinds[task.kind] }} #{{ task.id }}</strong>
        <el-tag :type="task.error ? 'warning' : task.status === 'SUCCEEDED' ? 'success' : 'info'">
          {{ status(task) }}
        </el-tag>
      </div>
      <p>{{ events[task.target] || task.target }}</p>
      <el-text v-if="task.error" type="warning">{{ task.error }}</el-text>
      <p v-if="task.error === '提交结果未知'">请在网页核对上传结果，源文件已保留。</p>
      <p v-if="task.kind === 'COPY' && task.status === 'SUCCEEDED'">上传任务成功，网页可能延迟显示</p>
      <div v-if="task.external && task.kind === 'COPY'">复制 ID {{ task.external }}</div>
      <el-text size="small">尝试 {{ task.attempts }} 次 · {{ task.hash || '订阅 ' + task.subscription }}</el-text>
      <div v-if="task.next">下次执行 {{ new Date(task.next).toLocaleString() }}</div>
      <div v-if="task.succeeded">完成于 {{ new Date(task.succeeded).toLocaleString() }}</div>
      <div v-if="task.retainUntil">本地至少保留至 {{ new Date(task.retainUntil).toLocaleString() }}</div>
      <el-button v-if="actions[task.action]" type="primary" text :disabled="busy" @click="resume(task)">
        {{ actions[task.action] }}
      </el-button>
    </el-card>
  </el-scrollbar>
</template>

<script setup>
import {ref, onMounted} from 'vue'
import {ElMessage} from 'element-plus'
import * as http from '@/js/http.js'

const rows = ref([])
const busy = ref(false)
const kinds = {COPY: '上传', MESSAGE: 'Server酱', DOWNLOAD: '下载'}
const events = {DOWNLOAD_START: '开始下载', DOWNLOAD_END: '下载完成', ERROR: '错误', OMIT: '缺集',
  PROCRASTINATING: '摸鱼检测', COMPLETED: '订阅完结'}
const actions = {retryUpload: '重试上传', continueUpload: '继续查询原任务', resendMessage: '补发消息'}
const statuses = {READY: '待执行', CLAIMED: '准备中', INTENT: '提交中', ACCEPTED: '已受理',
  UNKNOWN: '待确认', SUCCEEDED: '已完成', CANCELLED: '已取消', FAILED: '失败'}
const status = task => {
  if (task.status === 'UNKNOWN' && task.external) return '查询暂停'
  if (task.kind === 'MESSAGE' && task.action === 'resendMessage') return '待补发'
  return statuses[task.status]
}

async function load() {
  busy.value = true
  try {
    rows.value = (await http.deliveryTasks()).data
  } finally {
    busy.value = false
  }
}

async function resume(task) {
  if (busy.value || !Object.hasOwn(actions, task.action)) return
  busy.value = true
  try {
    const result = await http[task.action](task.hash, task.id)
    ElMessage.success(result.message)
    await load()
  } finally {
    busy.value = false
  }
}

onMounted(load)
</script>

<style scoped>
.task-header { display: flex; flex-wrap: wrap; gap: 4px; justify-content: space-between; align-items: center; }
.task { overflow-wrap: anywhere; margin-bottom: 8px; }
.task p { margin: 6px 0; }
</style>
