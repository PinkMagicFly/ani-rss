<template>
  <el-dialog v-model="open" append-to-body :title="ani?.title + ' · 逐集进度'" width="min(960px, 96vw)">
    <div v-loading="busy" class="progress">
      <el-alert v-if="readonly" title="恢复模式只读 · 暂停补集、补传和历史确认" :closable="false"/>
      <template v-if="view">
        <div class="line">
          <strong>{{ outcome }}</strong>
          <span>已播至 {{ view.high || '待核对' }} / {{ view.total || '总数未知' }}</span>
          <el-tag v-if="view.paused" type="info">手动暂停</el-tag>
          <el-tag v-else-if="view.stopped" type="success">已自动停订</el-tag>
        </div>
        <div class="line">
          <el-tag v-for="[name, count] in totals" :key="name" effect="plain">{{ name }} {{ count }}</el-tag>
        </div>
        <div class="line">
          <label>起点 <el-input-number v-model="start" :min="1" :max="10000" controls-position="right"/></label>
          <label>确认已播至 <el-input-number v-model="aired" :min="0" :max="10000" controls-position="right"/></label>
          <label>延播 <el-input v-model="delayed" style="width:110px" placeholder="如 6,8"/></label>
          <el-button @click="preview" :disabled="busy">预览范围</el-button>
        </div>
        <el-text size="small">已播至填 0 时按本地记录与 RSS 判断。勾选后确认历史只计入进度，不会删除文件。每轮最多处理两集。</el-text>
        <el-alert v-for="warning in view.warnings" :key="warning" :title="warning" type="warning" :closable="false"/>
        <el-alert v-if="dirty" title="请先预览新范围，再确认或执行" type="info" :closable="false"/>
        <el-table :data="view.rows" max-height="42vh" empty-text="暂无已播记录，可先刷新订阅">
          <el-table-column label="历史" width="56">
            <template #default="{row}">
              <el-checkbox v-if="row.confirmable" :disabled="readonly" :model-value="history.includes(row.number)"
                           :aria-label="'确认第 ' + row.number + ' 集'" @change="check(row.number, $event)"/>
            </template>
          </el-table-column>
          <el-table-column label="集号" width="98">
            <template #default="{row}">{{ row.type }} {{ row.number }}</template>
          </el-table-column>
          <el-table-column label="处理" min-width="178">
            <template #default="{row}">
              <el-tag v-if="row.status === 'SKIP'" type="info">已跳过</el-tag>
              {{ row.reason }}
            </template>
          </el-table-column>
          <el-table-column prop="source" label="来源与集号" min-width="205"/>
          <el-table-column label="操作" width="116" fixed="right">
            <template #default="{row}">
              <el-popconfirm v-if="row.retry" title="已核对失败任务的目标没有残留？未决任务只继续查询原 ID。"
                             width="250" @confirm="act('UPLOAD', row.number)">
                <template #reference><el-button link type="primary" :disabled="blocked">仅重试上传</el-button></template>
              </el-popconfirm>
              <el-popconfirm v-else-if="row.selectable" :title="'确认补第 ' + row.number + ' 集？'"
                             @confirm="act('DOWNLOAD', row.number)">
                <template #reference><el-button link type="primary" :disabled="blocked">补指定集</el-button></template>
              </el-popconfirm>
            </template>
          </el-table-column>
        </el-table>
        <div class="line actions">
          <el-button @click="load()" :disabled="busy">刷新记录</el-button>
          <el-button type="primary" plain :disabled="readonly || busy || dirty" @click="act('CONFIRM')">
            {{ history.length ? '确认历史已处理 (' + history.length + ')' : '确认范围' }}
          </el-button>
          <el-button type="primary" :disabled="blocked || view.ended" @click="act('RUN')">执行一轮</el-button>
        </div>
      </template>
    </div>
  </el-dialog>
</template>

<script setup>
import {ref, computed} from 'vue'
import {episodeProgress} from '@/js/http.js'
import {ElMessage} from 'element-plus'

const props = defineProps(['mode'])
const readonly = computed(() => ['LOCAL', 'DELIVERY'].includes(props.mode))
const open = ref(false), busy = ref(false), view = ref(), ani = ref()
const start = ref(1), aired = ref(0), delayed = ref(''), history = ref([])
const pending = ref(false)
const range = computed(() => ({
  start: start.value, aired: aired.value,
  deferred: delayed.value.trim() ? [...new Set(delayed.value.trim().split(/[,，、\s]+/).map(Number))] : []
}))
const dirty = computed(() => JSON.stringify(range.value) !== JSON.stringify(view.value?.range))
const blocked = computed(() => readonly.value || busy.value || dirty.value || pending.value || view.value?.review ||
    view.value?.paused || history.value.length > 0)
const outcome = computed(() => !view.value.ended
    ? (view.value.review ? '待确认范围' : view.value.paused ? '已暂停' : '追更中') : view.value.excluded
    ? '按设置结束，跳过 ' + view.value.excluded + ' 集' : '已齐')
const totals = computed(() => {
  const rows = view.value.rows
  const count = (...names) => rows.filter(row => names.includes(row.status)).length
  return [['下载完成', rows.filter(r => r.downloaded).length], ['上传成功', rows.filter(r => r.uploaded).length],
    ['待传', count('UPLOAD', 'COPYING')], ['缺集', count('DOWNLOAD', 'WAIT')], ['已跳过', count('SKIP')],
    ['待确认', count('REVIEW', 'OUTSIDE')], ['历史收录', count('HISTORY')]]
})
function check(number, value) {
  history.value = history.value.filter(n => n !== number)
  if (value) history.value.push(number)
}
async function load(action = 'PREVIEW', number, proposed) {
  if (busy.value) return
  busy.value = true
  try {
    const request = {id: ani.value.id, action, number, range: proposed, revision: view.value?.revision,
      history: action === 'CONFIRM' ? history.value : []}
    const {data} = await episodeProgress(request)
    view.value = data
    start.value = data.range.start
    aired.value = data.range.aired
    delayed.value = data.range.deferred.join(',')
    pending.value = action === 'PREVIEW' && !!proposed
    history.value = []
    if (action !== 'PREVIEW') {
      ElMessage.success(action === 'CONFIRM' ? '已保存范围与历史' : '已处理，请查看逐集结果')
      window.$reLoadList?.()
    }
  } catch {
    ElMessage.error('读取或提交失败，请刷新核对')
  } finally {
    busy.value = false
  }
}
function preview() {
  if (![range.value.start, range.value.aired, ...range.value.deferred].every(Number.isInteger))
    return ElMessage.error('请输入整数集号')
  return load('PREVIEW', undefined, range.value)
}
function act(action, number) {
  if (readonly.value || dirty.value || (action !== 'CONFIRM' && blocked.value)) return
  return load(action, number, action === 'CONFIRM' ? view.value.range : undefined)
}
function show(item) {
  if (busy.value) return
  ani.value = item
  view.value = undefined
  open.value = true
  return load()
}
defineExpose({show})
</script>

<style scoped>
.progress { min-height: 100px; display: grid; gap: 12px; grid-template-columns: minmax(0, 1fr); }
.line { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 12px; }
.line .el-input-number { width: 104px; }
.line .el-button { margin: 0; }
.actions { justify-content: flex-end; }
</style>
