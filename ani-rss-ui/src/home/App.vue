<template>
  <main class="content" :class="{recovery: restricted}">
    <div v-if="mode !== 'NORMAL'" class="pause" role="status">
      {{ notices[mode] || '无法确定恢复模式，操作已暂停' }}
      <el-button v-if="mode === 'ERROR'" link @click="checkMode">重新读取</el-button>
    </div>
    <template v-if="ready">
      <header>
        <strong>ANI-RSS</strong>
        <nav aria-label="主导航">
          <button class="selected" @click="title = ''; yearMonth = ''; selectChange()">订阅</button>
          <button @click="tasks.show()">任务</button>
          <button :disabled="restricted" @click="logs.show()">日志</button>
          <button :disabled="restricted" @click="config.show()">设置</button>
        </nav>
      </header>
      <div class="toolbar">
        <el-input v-model="title" clearable placeholder="搜索订阅" prefix-icon="Search"/>
        <el-select v-model="yearMonth" clearable placeholder="全部月份" @change="selectChange">
          <el-option v-for="it in list?.yearMonth()" :key="it" :value="it"/>
        </el-select>
        <el-select v-model="enable" @change="selectChange">
          <el-option v-for="it in ['全部', '已启用', '未启用']" :key="it" :value="it"/>
        </el-select>
        <div class="actions">
          <el-button :disabled="restricted" @click="manage.show()" text bg>管理</el-button>
          <popconfirm title="立即刷新全部订阅？" @confirm="refreshAni">
            <template #reference>
              <el-button :disabled="restricted" :loading="busy" text bg>刷新全部</el-button>
            </template>
          </popconfirm>
          <el-dropdown trigger="click" :disabled="restricted">
            <el-button type="primary" :disabled="restricted" icon="Plus">添加</el-button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item @click="add.show()">添加订阅</el-dropdown-item>
                <el-dropdown-item @click="collection.show()">添加合集</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </div>
      <List ref="list" :title="title" :filter="filter" :mode="mode"/>
      <Config ref="config"/>
      <Add ref="add"/>
      <Logs ref="logs"/>
      <Manage ref="manage"/>
      <Collection ref="collection"/>
      <TorrentsInfos ref="tasks" :mode="mode" @logs="logs.show($event)"/>
    </template>
  </main>
</template>

<script setup>
import {computed, ref, onMounted} from 'vue'
import {ElMessage} from 'element-plus'
import {useLocalStorage} from '@vueuse/core'
import Config from './Config.vue'
import List from './List.vue'
import Add from './Add.vue'
import Logs from './Logs.vue'
import Popconfirm from '@/other/Popconfirm.vue'
import Manage from './Manage.vue'
import Collection from './Collection.vue'
import TorrentsInfos from './TorrentsInfos.vue'
import {initLayout} from '@/js/global.js'
import * as http from '@/js/http.js'

const notices = {
  LOADING: '正在读取恢复模式…',
  LOCAL: '本地恢复 · 只读。RSS、下载、重命名、上传、消息、清理、资料更新与备份均暂停。日志和设置不可用。',
  DELIVERY: '投递恢复 · 仅上传和消息运行。RSS、下载、重命名、清理、资料更新与备份暂停。日志和设置不可用。',
  MANUAL: '手动恢复 · 可单条刷新、预览、补集及核对文件。自动 RSS、清理、资料更新与备份暂停。设置、日志和订阅编辑不可用。'
}
const mode = ref('LOADING')
const ready = computed(() => ['LOCAL','MANUAL','DELIVERY','NORMAL'].includes(mode.value))
const restricted = computed(() => mode.value !== 'NORMAL')
const collection = ref(), manage = ref(), tasks = ref(), config = ref(), add = ref(), logs = ref(), list = ref()
const title = ref(''), yearMonth = ref(''), busy = ref(false)
const enable = useLocalStorage('select-enable', '已启用')
const filter = ref(() => true)
function selectChange() {
  filter.value = item => (enable.value === '全部' || item.enable === (enable.value === '已启用'))
      && (!yearMonth.value || item.releaseDate?.startsWith(yearMonth.value))
}
async function refreshAni() {
  if (busy.value || restricted.value) return
  busy.value = true
  try {
    const result = await http.refreshAll()
    ElMessage.success(result.message)
    window.$reLoadList()
  } catch {
    ElMessage.warning('刷新未完成')
  } finally {
    busy.value = false
  }
}
async function checkMode() {
  mode.value = 'LOADING'
  try {
    mode.value = (await http.recoveryMode()).data
    if (!ready.value) mode.value = 'ERROR'
  } catch {
    mode.value = 'ERROR'
  }
}
onMounted(() => {
  initLayout()
  selectChange()
  checkMode()
})
</script>

<style scoped>
.content { height: 100%; display: flex; flex-direction: column; padding: 0 12px; }
.pause { position: relative; z-index: 9999; background: var(--el-color-warning-light-9); color: var(--el-text-color-primary); padding: 8px; line-height: 1.5; font-size: 13px; }
header, nav, .toolbar, .actions { display: flex; gap: 8px; align-items: center; }
header { padding: 12px 8px; gap: 28px; border-bottom: 1px solid var(--el-border-color); }
strong { letter-spacing: 1px; }
button { cursor: pointer; }
nav button { font-size: 15px; font-weight: 600; padding: 8px 16px; border: 0; background: none; color: var(--el-text-color-regular); border-radius: 8px; }
nav button:disabled { cursor: default; color: var(--el-text-color-disabled); }
nav .selected, nav button:enabled:hover { color: var(--el-color-primary); background: var(--el-color-primary-light-9); }
.toolbar { margin: 16px 8px 4px; flex-wrap: wrap; }
.toolbar .el-input { max-width: 300px; }
.toolbar .el-select { width: 136px; }
.actions { margin-left: auto; }
.actions button { margin: 0; }
@media (max-width: 740px) {
  header { gap: 10px; justify-content: space-between; }
  nav { gap: 0; }
  nav button { padding: 8px; }
  .toolbar .el-select { flex: 1; }
  .toolbar .el-input { max-width: none; }
  .actions { width: 100%; justify-content: space-between; }
}
</style>
