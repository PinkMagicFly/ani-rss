<template>
  <Preview ref="preview" :ani="props.ani"/>
  <StandbyRss ref="standbyRss" :ani="props.ani"/>
  <Mikan ref="mikanRef" @callback="mikanCallback"/>
  <TmdbGroup ref="tmdbGroupRef" :ani="props.ani"/>
  <div style="height: 500px;" :inert="okLoading">
    <el-scrollbar style="padding: 0 12px;" height="500" ref="scrollbar">
      <el-form class="subscription-form" label-width="auto" @submit.prevent>
        <el-form-item label="标题">
          <div style="width: 100%;">
            <div>
              <el-input v-model:model-value="props.ani.title" style="width: 100%"/>
            </div>
            <div class="change-title-button">
              <el-button :disabled="!ani.bgmUrl" :loading="getBgmNameLoading"
                         bg
                         icon="DocumentAdd" text @click="getBgmName">
                使用 Bangumi
              </el-button>
              <el-button @click="props.ani.title = ani.themoviedbName"
                         icon="DocumentAdd"
                         :disabled="props.ani.title === ani.themoviedbName || !ani.themoviedbName?.length" bg text>
                使用 TMDB
              </el-button>
            </div>
          </div>
        </el-form-item>
        <el-form-item label="TMDB">
          <div style="display: flex;width: 100%;justify-content: space-between;">
            <div class="el-input is-disabled">
              <div class="el-input__wrapper" tabindex="-1"
                   style="pointer-events: auto;cursor: auto;justify-content: left;padding: 0 11px;">
                <el-link v-if="props.ani?.tmdb?.id"
                         type="primary"
                         :href="`https://www.themoviedb.org/${props.ani.ova ? 'movie' : 'tv'}/${props.ani.tmdb.id}`"
                         target="_blank">
                  {{ props.ani.themoviedbName || 'TMDB #' + props.ani.tmdb.id }}
                </el-link>
                <span v-else>{{ props.ani.themoviedbName }}</span>
              </div>
            </div>
            <div style="width: 4px;"></div>
            <el-button title="手动获取 TMDB 标题" icon="Refresh" bg text @click="getThemoviedbName" :loading="getThemoviedbNameLoading"/>
          </div>
        </el-form-item>
        <el-form-item v-if="!props.ani.ova && props.ani.tmdb" label="剧集组">
          <div class="tmdb-group">
            <el-input v-model="props.ani.tmdb['tmdbGroupId']" placeholder="留空不使用剧集组"/>
            <div style="width: 4px;"/>
            <el-button bg icon="Menu" text @click="tmdbGroupRef?.show"/>
          </div>
        </el-form-item>
        <el-form-item label="Bangumi">
          <el-input v-model:model-value="props.ani.bgmUrl" placeholder="https://bgm.tv/subject/123"/>
        </el-form-item>
        <el-form-item label="主 RSS">
          <div style="width: 100%;" class="flex">
            <el-input v-model:model-value="props.ani.subgroup" style="width: 140px" placeholder="字幕组"/>
            <div style="width: 6px;"></div>
            <el-input v-model:model-value="props.ani.url" placeholder="https://xxx.xxx"/>
            <div style="width: 6px;"></div>
            <el-button bg text
                       @click="mikanShow"
                       icon="VideoCamera"/>
          </div>
        </el-form-item>
        <el-form-item label="备用 RSS">
          <div class="form-item-flex">
            <el-button bg icon="EditPen" text @click="standbyRss?.show">管理</el-button>
          </div>
        </el-form-item>
        <el-form-item label="RSS 计划">
          <div style="width: 100%;">
            <div>
              <el-switch v-model="props.ani.customRssScheduleEnable" :disabled="!validSchedule(ani) && !ani.customRssScheduleEnable"/>
              <el-text v-if="!validSchedule(ani)" size="small">请选择星期和时间后启用</el-text>
            </div>
            <div style="display: flex; width: 100%; margin-top: 6px;">
              <el-select
                  v-model="props.ani.rssScheduleWeeks"
                  collapse-tags
                  collapse-tags-tooltip
                  multiple
                  placeholder="选择星期"
                  style="width: 100%;">
                <el-option :value="1" label="周日"/>
                <el-option :value="2" label="周一"/>
                <el-option :value="3" label="周二"/>
                <el-option :value="4" label="周三"/>
                <el-option :value="5" label="周四"/>
                <el-option :value="6" label="周五"/>
                <el-option :value="7" label="周六"/>
              </el-select>
            </div>
            <div style="display: flex; width: 100%; margin-top: 6px;">
              <el-time-picker
                  v-model="props.ani.rssScheduleTime"
                  format="HH:mm"
                  placeholder="选择时间"
                  value-format="HH:mm"
                  style="width: 180px;"/>
              <div style="width: 8px;"/>
              <el-text class="mx-1" size="small">
                开启后在指定星期和时间额外触发RSS检查，并且仍保留全局默认轮询
              </el-text>
            </div>
          </div>
        </el-form-item>
        <el-form-item label="下载规则模板">
          <el-select
              v-model="props.ani.rssDownloadRuleName"
              clearable
              filterable
              placeholder="不使用"
              style="width: 100%;">
            <el-option label="不使用" value=""/>
            <el-option
                v-for="item in downloadRuleTemplates"
                :key="item.name"
                :label="item.name"
                :value="item.name"/>
          </el-select>
        </el-form-item>
        <el-form-item label="日期">
          <div class="form-item-flex">
            <el-date-picker
                style="max-width: 150px;"
                v-model="props.ani.releaseDate"
                value-format="YYYY-MM-DD"
            />
          </div>
        </el-form-item>
        <el-form-item label="季">
          <div class="form-item-flex">
            <el-input-number style="max-width: 200px"
                             :min="0"
                             v-model="props.ani.season"
                             :disabled="props.ani.ova"/>
          </div>
        </el-form-item>
        <el-form-item label="集数偏移">
          <div class="form-item-flex">
            <el-input-number v-model:model-value="props.ani.offset" :disabled="props.ani.ova"/>
          </div>
        </el-form-item>
        <el-form-item label="偏移作用">
          <div class="form-item-flex">
            <el-radio-group :disabled="props.ani.ova"
                            :model-value="props.ani.offsetScope || 'BOTH'"
                            @update:model-value="value => props.ani.offsetScope = value">
              <el-radio-button value="BOTH">全部</el-radio-button>
              <el-radio-button value="RENAME">仅文件</el-radio-button>
              <el-radio-button value="EPISODE">仅标记</el-radio-button>
            </el-radio-group>
          </div>
        </el-form-item>
        <el-form-item label="总集数">
          <div class="form-item-flex">
            <el-input-number v-model:model-value="props.ani.totalEpisodeNumber" :min="0"/>
            <el-checkbox v-model="ani.totalEpisodeNumberLocked">锁定总集数，跳过自动和强制更新</el-checkbox>
          </div>
        </el-form-item>
        <el-form-item label="匹配">
          <Exclude ref="match" v-model:exclude="props.ani.match" :import-exclude="false"/>
        </el-form-item>
        <el-form-item label="排除">
          <Exclude ref="exclude" v-model:exclude="props.ani.exclude" :import-exclude="true"/>
        </el-form-item>
        <el-form-item label="全局排除">
          <el-switch v-model:model-value="props.ani['globalExclude']"/>
        </el-form-item>
        <el-form-item label="剧场版">
          <el-switch v-model:model-value="props.ani.ova"/>
        </el-form-item>
        <el-form-item label="自定义集数规则">
          <div style="width: 100%;">
            <div>
              <el-switch v-model:model-value="props.ani.customEpisode"/>
            </div>
            <div style="display: flex;width: 100%;">
              <el-input style="width: 100%"
                        :disabled="!props.ani.customEpisode"
                        v-model:model-value="props.ani.customEpisodeStr"/>
              <div style="width: 4px;"></div>
              <el-input-number v-model:model-value="props.ani.customEpisodeGroupIndex"
                               :disabled="!props.ani.customEpisode"/>
            </div>
          </div>
        </el-form-item>
        <el-form-item label="其它">
          <el-checkbox v-model="props.ani.omit" label="遗漏检测"/>
          <el-checkbox v-model="props.ani.downloadNew" label="只下载最新集"/>
          <el-checkbox v-model="props.ani['procrastinating']" label="摸鱼检测"/>
        </el-form-item>
        <el-form-item label="自动上传">
          <el-switch v-model="ani.upload"/>
          <span class="hint">{{ ani.upload ? channelHint(settings, true, ani) : '本订阅保留本地文件' }}</span>
        </el-form-item>
        <el-form-item label="消息通知">
          <el-switch v-model="ani.message"/>
          <span class="hint">{{ ani.message ? channelHint(settings, false) : '本订阅不发送消息' }}</span>
        </el-form-item>
        <el-form-item label="文件清理">
          <div style="width: 100%;">
            <div>
              <el-switch v-model="props.ani.autoDeleteLocalFilesEnable"/>
            </div>
            <div style="display: flex; width: 100%;">
              <el-input-number
                  v-model="props.ani.autoDeleteLocalFilesHours"
                  :disabled="!props.ani.autoDeleteLocalFilesEnable"
                  :min="2"/>
              <div style="width: 8px;"/>
              <el-text class="mx-1" size="small">
                本集全部文件确认上传后保留的小时数，至少 2 小时。只清理已登记且无占用的视频和字幕。
              </el-text>
            </div>
          </div>
        </el-form-item>
        <el-form-item label="启用">
          <el-switch v-model:model-value="props.ani.enable"/>
        </el-form-item>
        <details>
          <summary>高级设置 · {{ overrides(ani) ? '已覆盖 ' + overrides(ani) : '使用全局默认值' }}</summary>
          <p>关闭对应开关即可恢复全局默认值。折叠会保留所有设置。</p>
        <el-form-item label="下载目录">
          <div style="width: 100%;">
            <div>
              <el-switch v-model:model-value="props.ani.customDownloadPath"/>
            </div>
            <div>
              <el-input type="textarea" style="width: 100%" :disabled="!props.ani.customDownloadPath"
                        :autosize="{ minRows: 2}"
                        v-model:model-value="props.ani.downloadPath"/>
            </div>
            <div style="display: flex;justify-content: space-between;margin-top: 6px;">
              <el-button :disabled="!props.ani.customDownloadPath" :loading="downloadPathLoading" bg icon="Refresh"
                         text
                         @click="downloadPath"/>
              <el-text class="mx-1" size="small">
                最终下载位置以 <strong>预览</strong> 为准
              </el-text>
            </div>
          </div>
        </el-form-item>
        <el-form-item label="上传目录">
          <div style="width: 100%;">
            <div>
              <el-switch v-model="props.ani.customUploadEnable"/>
            </div>
            <div>
              <el-input
                  v-model="props.ani.customUploadPathTarget"
                  :autosize="{ minRows: 2}"
                  :disabled="!props.ani.customUploadEnable"
                  style="width: 100%"
                  type="textarea"/>
            </div>
          </div>
        </el-form-item>
        <el-form-item label="重命名模版">
          <div style="width: 100%">
            <el-switch v-model="props.ani['customRenameTemplateEnable']"/>
            <br>
            <el-input v-model:model-value="props.ani['customRenameTemplate']"
                      :disabled="!props.ani['customRenameTemplateEnable']"
                      placeholder="${title} S${seasonFormat}E${episodeFormat}"/>
            <br>
            <el-link
                style="font-size: var(--el-font-size-extra-small)"
                type="primary"
                href="https://docs.wushuo.top/config/basic/rename#rename-template"
                target="_blank">
              详细说明
            </el-link>
          </div>
        </el-form-item>
        <el-form-item label="自定义标签">
          <div>
            <el-switch v-model="props.ani.customTagsEnable"/>
            <div
                :style="{ opacity: props.ani.customTagsEnable ? 1 : 0.4, 'pointer-events': props.ani.customTagsEnable ? 'auto' : 'none' }">
              <custom-tags :config="props.ani"/>
            </div>
          </div>
        </el-form-item>
        </details>
      </el-form>
    </el-scrollbar>
  </div>
  <div style="display: flex;justify-content: space-between;width: 100%;margin-top: 10px;">
    <div>
      <el-button v-if="ani.formBatch" :disabled="okLoading" :loading="refreshing" bg text icon="Refresh" @click="refreshAni">刷新</el-button>
    </div>
    <div>
      <el-button :disabled="okLoading" @click="preview.show()" bg text icon="Grid">预览</el-button>
      <el-button icon="Check" type="primary" :loading="okLoading" @click="save" text bg>确定
      </el-button>
    </div>
  </div>
</template>

<script setup>

import Exclude from "@/config/Exclude.vue";
import Preview from "./Preview.vue";
import {onMounted, ref} from "vue";
import {ElMessage, ElText} from "element-plus";
import StandbyRss from "./StandbyRss.vue";
import Mikan from "./Mikan.vue";
import TmdbGroup from "./TmdbGroup.vue";
import CustomTags from "@/config/CustomTags.vue";
import * as http from "@/js/http.js";
import {getBgmTitle} from "@/js/http.js";

import {overrides, validSchedule} from '@/js/ani.js'
import {channelHint} from '@/js/config.js'

const settings = ref()
const refreshing = ref(false)

function save() {
  if (okLoading.value) return
  if (props.ani.customRssScheduleEnable && !validSchedule(props.ani)) {
    return ElMessage.warning('请填写有效星期和时间，或关闭 RSS 计划')
  }
  okLoading.value = true
  emit('callback', () => { okLoading.value = false })
}

const mikanRef = ref()
const tmdbGroupRef = ref()

let standbyRss = ref()
let downloadRuleTemplates = ref([])

let preview = ref()
let okLoading = ref(false)

let getThemoviedbNameLoading = ref(false)

let getThemoviedbName = () => {
  if (!props.ani.title.length) {
    return
  }

  getThemoviedbNameLoading.value = true
  http.getThemoviedbName(props.ani)
      .then(res => {
        ElMessage.success(res.message)
        props.ani['themoviedbName'] = res.data['themoviedbName']
        props.ani['tmdb'] = res.data['tmdb']
      })
      .catch(() => ElMessage.warning('已保留原 TMDB 信息'))
      .finally(() => {
        getThemoviedbNameLoading.value = false
      })
}

let exclude = ref()
let match = ref()

onMounted(() => {
  init()
  loadRuleTemplates()
})

let scrollbar = ref()

let init = () => {
  scrollbar.value?.setScrollTop(0)
}

let loadRuleTemplates = () => {
  http.config()
      .then(res => {
        settings.value = res.data
        downloadRuleTemplates.value = (res.data.rssDownloadRuleTemplates || [])
            .filter(it => it?.name)
      })
}

async function refreshAni() {
  if (refreshing.value) return
  refreshing.value = true
  try {
    const result = await http.refreshAni(props.ani)
    ElMessage.success(result.message)
    window.$reLoadList()
  } catch {
    ElMessage.warning('刷新失败，编辑内容已保留')
  } finally {
    refreshing.value = false
  }
}

let downloadPathLoading = ref(false)
let downloadPath = () => {
  downloadPathLoading.value = true
  let newAni = JSON.parse(JSON.stringify(props.ani))
  newAni.customDownloadPath = false
  http.downloadPath(newAni)
      .then(res => {
        props.ani.downloadPath = res.data.downloadPath
      })
      .finally(() => {
        downloadPathLoading.value = false
      })
}

let getBgmNameLoading = ref(false)

let getBgmName = () => {
  getBgmNameLoading.value = true
  getBgmTitle(props.ani)
      .then(res => {
        props.ani.title = res.data
      })
      .finally(() => {
        getBgmNameLoading.value = false
      })
}

let mikanCallback = v => {
  let {group, match, url} = v
  props.ani.url = url
  props.ani.subgroup = group

  let newMatch = JSON.parse(match).map(s => `{{${group}}}:${s}`)

  // 剔除旧的同字幕组规则
  props.ani.match = props.ani.match.filter(it => it.indexOf(`{{${group}}}:`) !== 0)

  props.ani.match.push(...newMatch)
}

let mikanShow = () => {
  let query = props.ani.mikanTitle ? props.ani.mikanTitle : props.ani.title;

  if (props.ani.url) {
    let url = new URL(props.ani.url);
    let searchParams = url.searchParams;
    let bangumiId = searchParams.get("bangumiId");
    if (bangumiId) {
      query = `bangumiId: ${bangumiId}`
    }
  }

  mikanRef.value?.show(query)
}

let props = defineProps(['ani'])
const emit = defineEmits(['callback'])
</script>

<style scoped>
.change-title-button {
  width: 100%;
  justify-content: end;
  display: flex;
  margin-top: 12px;
}

.tmdb-group {
  display: flex;
  width: 100%;
  justify-content: space-between;
}

.hint { margin-left: 10px; }
.form-item-flex {
  flex-wrap: wrap;
  gap: 8px;
  width: 100%;
  display: flex;
  justify-content: end;
}
</style>
