<template>
  <Mikan ref="mikan" @callback="mikanCallback"/>
  <Bgm ref="bgmRef" @callback="it => {
    ani.title = it['name_cn'] ? it['name_cn'] : it['name']
    ani.bgmUrl = it.url
  }"/>
  <el-dialog v-model="dialogVisible" center title="添加订阅"
             :close-on-click-modal="!rssButtonLoading"
             :close-on-press-escape="!rssButtonLoading"
             :show-close="!rssButtonLoading"
  >
    <div v-show="showRss">
      <el-tabs tab-position="left" v-model="activeName">
        <el-tab-pane label="Mikan" name="mikan">
          <el-form label-width="auto"
                   style="height: 260px"
                   @submit="(event)=>{
                event.preventDefault()
             }">
            <el-form-item label="RSS 地址">
              <div style="width: 100%">
                <el-input
                    :disabled="rssButtonLoading"
                    type="textarea"
                    :autosize="{ minRows: 2}"
                    v-model:model-value="ani.url"
                    placeholder="https://mikanani.me/RSS/Bangumi?bangumiId=xxx&subgroupid=xxx"
                />
                <br>
                <div class="mikan-button">
                  <el-button @click="mikan?.show()" text bg icon="VideoCamera" type="primary"
                             :disabled="rssButtonLoading">Mikan
                  </el-button>
                </div>
                <div>
                  <el-text class="mx-1" size="small">
                    不支持聚合订阅，原因是如果一次过多更新会出现遗漏
                    <br>
                    不必在 mikan 网站添加订阅, 你可以通过上方👆 [Mikan] 按钮浏览字幕组订阅
                  </el-text>
                </div>
              </div>
            </el-form-item>
          </el-form>
        </el-tab-pane>
        <el-tab-pane label="Other" name="other">
          <el-form label-width="auto"
                   style="height: 200px"
                   @submit="(event)=>{
                event.preventDefault()
             }">
            <el-form-item label="番剧名称">
              <div class="flex" style="width: 100%;">
                <el-input
                    v-model:model-value="ani.title"
                    :disabled="rssButtonLoading"
                    placeholder="请勿留空"
                />
                <div style="width: 4px;"></div>
                <el-button :disabled="rssButtonLoading" bg icon="Search" text type="primary"
                           @click="bgmRef?.show(ani.title)"/>
              </div>
            </el-form-item>
            <el-form-item label="BgmUrl">
              <el-input
                  v-model:model-value="ani.bgmUrl"
                  placeholder="https://bgm.tv/subject/123456"
                  :disabled="rssButtonLoading"
              />
            </el-form-item>
            <el-form-item label="RSS 地址">
              <el-input
                  :disabled="rssButtonLoading"
                  :autosize="{ minRows: 2}"
                  type="textarea"
                  v-model:model-value="ani.url"
                  placeholder="https://xxxx.com/a.xml"
              />
            </el-form-item>
          </el-form>
        </el-tab-pane>
      </el-tabs>
      <div class="action">
        <el-button :loading="rssButtonLoading" @click="getRss" text bg icon="Check">确定</el-button>
      </div>
    </div>
    <div v-if="!showRss">
      <Ani v-model:ani="ani" @callback="addAni"/>
    </div>
  </el-dialog>
</template>

<script setup>
import {ref} from "vue";
import {ElMessage} from "element-plus";
import Mikan from "./Mikan.vue";
import Ani from "./Ani.vue";
import Bgm from "./Bgm.vue";
import {aniData, newSubscription} from "@/js/ani.js";
import * as http from "@/js/http.js";

const showRss = ref(true)
const mikan = ref()
const bgmRef = ref()

const dialogVisible = ref(false)

const ani = ref(aniData)

const rssButtonLoading = ref(false)

const getRss = () => {
  if (rssButtonLoading.value) return
  if (activeName.value === 'other') {
    if (!ani.value.bgmUrl) {
      ElMessage.error('请选择在 Bangumi 中所对应的番剧')
      return
    }
  }
  rssButtonLoading.value = true
  ani.value.type = activeName.value
  http.rssToAni(ani.value)
      .then(res => {
        let match = ani.value['match'];
        ani.value = newSubscription(res.data)
        ani.value['match'] = match
        showRss.value = false
      })
      .catch(() => ElMessage.warning('请检查订阅资料后重试'))
      .finally(() => {
        rssButtonLoading.value = false
      })
}

const addAni = (fun) => {
  rssButtonLoading.value = true
  http.addAni(ani.value)
      .then(res => {
        ElMessage.success(res.message)
        window.$reLoadList()
        dialogVisible.value = false
      }).catch(() => {}).finally(() => { rssButtonLoading.value = false; fun() })
}

const activeName = ref('mikan')

const show = () => {
  ani.value = JSON.parse(JSON.stringify(aniData))
  activeName.value = 'mikan'
  showRss.value = true
  dialogVisible.value = true
  rssButtonLoading.value = false
}

let mikanCallback = v => {
  let {group, match, url} = v
  ani.value.url = url
  ani.value.match = JSON.parse(match)
      .map(s => `{{${group}}}:${s}`)
  getRss()
}

defineExpose({show})
</script>

<style scoped>
.mikan-button {
  width: 100%;
  display: flex;
  justify-content: end;
  margin-top: 8px;
}

.action {
  width: 100%;
  display: flex;
  justify-content: end;
  margin-top: 10px;
}
</style>
