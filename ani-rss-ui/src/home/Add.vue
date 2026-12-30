<template>
  <Mikan ref="mikan" @callback="mikanCallback"/>
  <Bgm ref="bgmRef" @callback="selectSubject"/>
  <el-dialog v-model="dialogVisible" title="添加订阅" :close-on-click-modal="false"
             :close-on-press-escape="!busy" :show-close="!busy">
    <el-form v-if="!ani" class="sources" label-position="top" :disabled="busy" @submit.prevent="getRss">
      <el-radio-group v-model="input.type" aria-label="订阅来源">
        <el-radio-button value="mikan">蜜柑</el-radio-button>
        <el-radio-button value="other">其他 RSS</el-radio-button>
      </el-radio-group>
      <el-form-item label="RSS 地址" required>
        <el-input type="textarea" :autosize="{minRows: 2, maxRows: 4}" v-model="input.url"
                  :placeholder="input.type === 'mikan' ? '粘贴蜜柑字幕组订阅链接' : '粘贴单部作品的 RSS 链接'"/>
        <el-button v-if="input.type === 'mikan'" link type="primary" @click="mikan?.show()">从蜜柑选择字幕组</el-button>
      </el-form-item>
      <el-form-item label="Bangumi 条目">
        <el-input v-model="input.bgmUrl" placeholder="https://bgm.tv/subject/123" clearable>
          <template #append><el-button @click="bgmRef?.show(input.title)">搜索</el-button></template>
        </el-input>
      </el-form-item>
      <el-form-item label="TMDB 条目">
        <el-input v-model="input.tmdbUrl" placeholder="剧集、季或电影链接（可选）" clearable/>
      </el-form-item>
      <el-form-item label="番剧名称">
        <el-input v-model="input.title" placeholder="留空自动获取，手填名称优先" clearable/>
      </el-form-item>
      <p>先从 Bangumi 获取名称和封面。缺少时按 TMDB 链接补全，未填链接时按名称匹配。</p>
      <div class="action"><el-button native-type="submit" :loading="busy" type="primary">读取资料</el-button></div>
    </el-form>
    <template v-else>
      <div class="summary">
        <AuthImage v-if="ani.cover" :src="'api/file?filename=' + encodeURIComponent(ani.cover)"
                   :alt="ani.title" width="48" height="68"/>
        <div>
          <strong>{{ ani.title }}</strong>
          <p>{{ coverLabel(ani) }}</p>
        </div>
        <el-button :disabled="busy" link type="primary" @click="ani = null">修改链接</el-button>
      </div>
      <el-alert v-if="notice" type="warning" :title="notice" :closable="false"/>
      <Ani v-model:ani="ani" @callback="addAni"/>
    </template>
  </el-dialog>
</template>

<script setup>
import {ref} from 'vue'
import {ElMessage} from 'element-plus'
import Mikan from './Mikan.vue'
import Ani from './Ani.vue'
import Bgm from './Bgm.vue'
import AuthImage from './AuthImage.vue'
import {newSubscription} from '@/js/ani.js'
import * as http from '@/js/http.js'

const mikan = ref(), bgmRef = ref()
const dialogVisible = ref(false), busy = ref(false)
const input = ref({}), ani = ref(null), notice = ref('')

function show() {
  input.value = {type: 'mikan', url: '', title: '', bgmUrl: '', tmdbUrl: '', match: []}
  ani.value = null
  dialogVisible.value = true
}

function coverLabel(item) {
  if (!item.cover || item.cover === 'cover.png') return '暂无封面'
  return item.image?.startsWith('https://image.tmdb.org/') ? 'TMDB 封面' : 'Bangumi 封面'
}

function selectSubject(item) {
  input.value.bgmUrl = 'https://bgm.tv/subject/' + item.id
}

function mikanCallback({group, match, url}) {
  input.value.url = url
  input.value.match = JSON.parse(match).map(s => `{{${group}}}:${s}`)
}

async function getRss() {
  if (busy.value) return
  const {type, url, title, bgmUrl, tmdbUrl, match} = input.value
  if (!url.trim()) return ElMessage.error('请填写 RSS 地址')
  if (type === 'other' && ![title, bgmUrl, tmdbUrl].some(v => v.trim()))
    return ElMessage.error('请填写 Bangumi、TMDB 链接或番剧名称')
  busy.value = true
  try {
    const result = await http.rssToAni({type, url: url.trim(), title: title.trim(), bgmUrl: bgmUrl.trim(), tmdbUrl: tmdbUrl.trim()})
    notice.value = result.message && !['success', '成功'].includes(result.message) ? result.message : ''
    ani.value = newSubscription({...result.data, match: type === 'mikan' ? [...match] : []})
  } catch {
    // The API already displays the specific error. Keep links and title available for correction.
  } finally {
    busy.value = false
  }
}

async function addAni(done) {
  busy.value = true
  try {
    const res = await http.addAni(ani.value)
    ElMessage.success(res.message)
    window.$reLoadList()
    dialogVisible.value = false
  } catch {
    // Keep the draft open on failure.
  } finally {
    busy.value = false
    done()
  }
}

defineExpose({show})
</script>

<style scoped>
.sources { margin-top: 10px; }
.sources .el-form-item { margin: 14px 0; }
p { color: var(--el-text-color-secondary); font-size: 13px; line-height: 1.6; margin: 4px 0; }
.action { display: flex; justify-content: end; margin-top: 16px; }
.summary { display: flex; gap: 12px; align-items: center; margin-bottom: 12px; }
.summary img { object-fit: cover; border-radius: 5px; }
.summary div { flex: 1; min-width: 0; overflow-wrap: anywhere; }
.el-alert { margin-bottom: 12px; }
</style>
