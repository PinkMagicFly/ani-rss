<template>
  <el-dialog v-model="dialogVisible" title="任务" :class="{recovering: mode !== 'NORMAL'}" width="min(1040px, 96vw)">
    <el-alert v-if="mode !== 'NORMAL'" type="warning" :closable="false"
              :title="mode === 'MANUAL' ? '手动恢复 · 可核对文件。清理、重试、日志与 qB 查询暂停。' : '恢复模式 · 文件操作、手动重试、清理、日志与 qB 查询暂停。'"/>
    <el-radio-group v-model="tab" @change="getTorrentsInfos" class="torrents-header">
      <el-radio-button value="delivery">本地记录</el-radio-button>
      <el-radio-button value="qb" :disabled="mode !== 'NORMAL'">下载进度</el-radio-button>
    </el-radio-group>
    <DeliveryTasks :mode="mode" @logs="emit('logs', $event)" v-if="tab === 'delivery' && dialogVisible"/>
    <div v-else class="torrents-container">
      <div class="torrents-header">
        <el-radio-group v-model="sortType" @change="changeSort">
          <el-radio-button v-for="sortType in sortTypeList" :value="sortType.value" :label="sortType.label"/>
        </el-radio-group>
      </div>
      <el-button @click="getTorrentsInfos" :loading="busy">刷新下载进度</el-button>
      <el-empty v-if="!torrentsInfos.length" description="当前无下载任务" class="torrents-empty"/>
      <el-scrollbar v-else class="torrents-scrollbar">
        <el-card v-for="torrentsInfo in torrentsInfos"
                 shadow="never"
                 class="torrents-card">
          <p>{{ torrentsInfo.name }}</p>
          <el-progress :percentage="torrentsInfo['progress']"/>
          <template #footer>
            <div class="flex torrents-footer">
              <div>
                <el-tag v-for="tag in torrentsInfo['tags']" class="torrents-tag-spacer" type="info">
                  {{ tag }}
                </el-tag>
              </div>
              <div>
                <el-tag class="torrents-tag-right" type="success">
                  {{ torrentsInfo['sizeStr'] }}&nbsp;MB
                </el-tag>
                <el-tag type="primary">
                  {{ torrentsInfo['state'] }}
                </el-tag>
              </div>
            </div>
          </template>
        </el-card>
      </el-scrollbar>
    </div>
  </el-dialog>
</template>

<script setup>
import DeliveryTasks from "./DeliveryTasks.vue"
import {ref} from "vue";
import * as http from "@/js/http.js";

const props = defineProps(['mode'])
const emit = defineEmits(['logs'])
const tab = ref('delivery')
// 记录排序方式
let sortType = ref('name')

let sortTypeList = [
  {
    label: "按名称排序",
    value: "name",
    fun: (value) => {
      return value.sort((a, b) => a.name.localeCompare(b.name));
    }
  },
  {
    label: "按进度排序",
    value: "progress",
    fun: (value) => {
      return value.sort((a, b) => b.progress - a.progress);
    }
  }
]

let dialogVisible = ref(false)

let show = () => {
  dialogVisible.value = true
  tab.value = 'delivery'
}

let torrentsInfos = ref([])

let changeSort = (type) => {
  sortType.value = type
  torrentsInfos.value = sortInfos(torrentsInfos.value)
}

let sortInfos = (infos) => {
  for (let sortTypeItem of sortTypeList) {
    let {value, fun} = sortTypeItem;
    if (value !== sortType.value) {
      continue
    }
    return fun(infos)
  }
  return infos;
}

const busy = ref(false)
async function getTorrentsInfos() {
  if (tab.value !== 'qb' || busy.value || props.mode !== 'NORMAL') return
  busy.value = true
  try {
    torrentsInfos.value = sortInfos((await http.torrentsInfos()).data)
  } catch {
    torrentsInfos.value = []
  } finally {
    busy.value = false
  }
}

defineExpose({show})
</script>

<style scoped>
.torrents-container {
  height: 500px;
  display: flex;
  flex-direction: column;
}

.torrents-header {
  text-align: center;
  margin-bottom: 10px;
  flex-shrink: 0;
}

.torrents-scrollbar {
  flex: 1;
  overflow: hidden;
}

.torrents-empty {
  flex: 1;
}

.torrents-card {
  margin-bottom: 4px;
}

.torrents-footer {
  width: 100%;
  justify-content: space-between;
}

.torrents-tag-spacer {
  margin-left: 4px;
}

.torrents-tag-right {
  margin-right: 4px;
}
</style>
