<template>
  <EpisodeProgress ref="progress" :mode="mode"/>
  <Preview ref="preview" :ani="selected" :readonly="restricted"/>
  <Edit ref="refEdit"/>
  <PlayList ref="playList"/>
  <Cover ref="refCover"/>
  <Del ref="refDel" :status="!restricted"/>
  <div class="list-container" v-loading="loading">
    <el-scrollbar class="hide-scrollbar">
      <div class="list-content">
        <el-empty v-if="!loading && !weekList.some(day => searchList(day.i).length)" description="暂无符合条件的订阅"/>
        <section v-for="day in weekList" :key="day.i">
          <h3 v-if="day.label && searchList(day.i).length">{{ day.label }}</h3>
          <div class="grid">
            <article v-for="item in searchList(day.i)" :key="item.id">
              <div class="card">
                <AuthImage v-if="!restricted && item.cover" :src="'api/file?filename=' + encodeURIComponent(item.cover)"
                           :alt="item.title" width="78" height="112" @click="refCover.show(item)"/>
                <div class="info">
                  <button class="title" :title="item.title" @click="openBgmUrl(item)">{{ item.title }}</button>
                  <p>{{ item.ova ? 'OVA' : '第 ' + item.season + ' 季' }} · {{ item.subgroup || '未知字幕组' }}
                    <span v-if="scoreShow"> · {{ item.score > 0 ? item.score.toFixed(1) + ' 分' : '暂无评分' }}</span>
                  </p>
                  <p>{{ item.enable ? '追更中' : '已暂停' }} · {{ item.upload ? '自动上传' : '仅本地' }} · {{ item.message ? '通知开' : '通知关' }}</p>
                  <p v-if="item.lastDownloadTime && item.lastDownloadFormat">{{ item.lastDownloadFormat }}</p>
                  <p v-if="overrides(item)">覆盖 {{ overrides(item) }}</p>
                  <p v-if="item.torrentBans?.length || item.episodeBans?.length || item.notDownload?.length">
                    禁种 {{ item.torrentBans?.length || 0 }} · 整集禁下 {{ item.episodeBans?.join('、') || '无' }}
                    <span v-if="item.notDownload?.length"> · 旧命名号 {{ item.notDownload.join('、') }}</span>
                  </p>
                </div>
              </div>
              <p class="summary">{{ item.progressSummary }}</p>
              <div class="actions">
                <el-button type="primary" size="small" plain @click="progress.show(item)">{{ item.progressLabel || '逐集进度' }}</el-button>
                <el-button link :disabled="restricted && mode !== 'MANUAL'" @click="showPreview(item)">预览</el-button>
                <el-button link v-if="showPlaylist" :disabled="restricted" @click="playList.show(item)">播放</el-button>
                <el-button link :disabled="restricted" @click="refEdit.show(item)">编辑</el-button>
                <el-button link v-if="mode === 'MANUAL'" :loading="refreshing === item.id" :disabled="!!refreshing" @click="refresh(item)">刷新</el-button>
                <el-button link type="danger" :disabled="restricted" @click="refDel.show([item])">删除</el-button>
              </div>
            </article>
          </div>
        </section>
        <div class="list-bottom-spacer"></div>
      </div>
    </el-scrollbar>
  </div>
</template>

<script setup>
import EpisodeProgress from "./EpisodeProgress.vue"
import {computed, nextTick, onMounted, onUnmounted, ref} from "vue";
import {ElMessage} from 'element-plus'
import AuthImage from './AuthImage.vue'
import Preview from './Preview.vue'
import {overrides} from '@/js/ani.js'
import Edit from "./Edit.vue";
import PlayList from "@/play/PlayList.vue";
import Cover from "./Cover.vue";
import Del from "./Del.vue";
import formatTime from "@/js/format-time.js";
import {displayConfig, listAni, refreshAni} from "@/js/http.js";

const progress = ref()
const restricted = computed(() => props.mode !== 'NORMAL')
const preview = ref(), selected = ref({}), refreshing = ref()
async function showPreview(item) {
  selected.value = JSON.parse(JSON.stringify(item))
  await nextTick()
  preview.value.show()
}
async function refresh(item) {
  if (refreshing.value) return
  refreshing.value = item.id
  try {
    ElMessage.success((await refreshAni(item)).message)
    getList()
  } catch {
    ElMessage.warning('刷新失败')
  } finally {
    refreshing.value = undefined
  }
}
const days = ['日', '一', '二', '三', '四', '五', '六']
const weekList = computed(() => {
  if (!weekShow.value) return [{i: 1, label: ''}]
  const today = new Date().getDay()
  return days.map((_, index) => {
    const day = (today - index + 7) % 7
    return {i: day + 1, label: '星期' + days[day]}
  })
})

const refEdit = ref()
const refDel = ref()
const loading = ref(true)
const playList = ref()
const scoreShow = ref(false)
const showPlaylist = ref(false)
const refCover = ref()

const searchList = (week) => {
  const text = props.title.trim()
  if (text.length < 1) {
    return list.value.filter(props.filter).filter(it => !weekShow.value || week === it.week)
  }
  return list.value
      .filter(props.filter)
      .filter(it => !weekShow.value || week === it.week)
      .filter(it => {
        let {title, pinyin, pinyinInitials} = it
        return title.indexOf(text) > -1 ||
            pinyin?.indexOf(text) > -1 ||
            pinyinInitials?.indexOf(text) > -1;
      });
}

const list = ref([])
const weekShow = ref(false)

let revision = 0
async function getList() {
  const current = ++revision
  loading.value = true
  try {
    const [{data: display}, {data}] = await Promise.all([displayConfig(), listAni()])
    if (current !== revision) return
    showPlaylist.value = display.showPlaylist
    weekShow.value = display.weekShow
    scoreShow.value = display.scoreShow
    list.value = display.showLastDownloadTime
        ? data.map(item => ({...item, lastDownloadFormat: formatTime(item.lastDownloadTime)})) : data
  } catch {
    if (current === revision) ElMessage.warning('订阅读取失败')
  } finally {
    if (current === revision) loading.value = false
  }
}

onMounted(() => {
  window.$reLoadList = getList
  getList()
})
onUnmounted(() => { delete window.$reLoadList })

let yearMonth = () => {
  return new Set(list.value
      .map(it => it['releaseDate'].replace(/-\d{2}$/, ''))
      .sort((a, b) => a > b ? -1 : 1)
  );
}

let openBgmUrl = (it) => {
  if (it.bgmUrl?.length) {
    if (/^https?:\/\//i.test(it.bgmUrl)) window.open(it.bgmUrl, '_blank', 'noopener,noreferrer')
    return
  }
  if (/^[1-9][0-9]*$/.test(it.tmdb?.id)) {
    window.open(`https://www.themoviedb.org/${it.ova ? 'movie' : 'tv'}/${it.tmdb.id}`, '_blank', 'noopener,noreferrer')
    return
  }
  if (it.title.length) {
    let title = it.title.replace(/ ?\((19|20)\d{2}\)/g, "").trim()
    title = title.replace(/ ?\[tmdbid=(\d+)]/g, "").trim()
    window.open(`https://bgm.tv/subject_search/${title}?cat=2`)
  }
}

defineExpose({
  yearMonth
})

let props = defineProps({
  mode: String,
  title: String,
  filter: Function
})

</script>

<style scoped>
.list-container { flex: 1; min-height: 0; }
.list-content { padding: 0 8px 24px; }
h3 { margin: 18px 0 10px; font-size: 16px; }
.grid { display: grid; grid-template-columns: repeat(auto-fill,minmax(min(100%,365px),1fr)); gap: 14px; }
article { display: flex; flex-direction: column; border-radius: 14px; padding: 16px; border: 1px solid var(--el-border-color); overflow-wrap: anywhere; }
.card { flex: 1; display: flex; gap: 14px; }
img { cursor: pointer; border-radius: 7px; object-fit: cover; }
.info { min-width: 0; }
.title { text-align: left; background: none; border: 0; cursor: pointer; font-weight: 600; font-size: 16px;
  line-height: 1.5; color: var(--el-text-color-primary); display: -webkit-box; -webkit-line-clamp: 2;
  -webkit-box-orient: vertical; overflow: hidden; overflow-wrap: anywhere; }
p { margin-top: 5px; color: var(--el-text-color-regular); font-size: 13px; line-height: 1.6; }
.summary { padding: 8px 10px; border-radius: 8px; background: var(--el-fill-color-light); margin: 12px 0; }
.actions { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; justify-content: space-between; }
.actions .el-button { margin: 0; }
</style>
