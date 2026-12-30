<template>
  <el-dialog v-model="open" title="设置" destroy-on-close :close-on-click-modal="false"
             :close-on-press-escape="!saving" :show-close="!saving">
    <div v-loading="loading" class="settings">
      <el-tabs v-if="config" v-model="tab" @tab-change="scroll?.setScrollTop(0)">
        <el-tab-pane v-for="label in tabs" :key="label" :name="label" :label="label"/>
      </el-tabs>
      <el-scrollbar ref="scroll" height="min(58vh, 560px)">
        <div v-if="config" class="pane" :inert="saving">
          <template v-if="tab === 'qBittorrent'">
            <Download :config="config"/>
            <details><summary>Trackers</summary><Trackers :config="config"/></details>
          </template>
          <Rss v-else-if="tab === 'RSS 模板'" :config="config"/>
          <Outputs v-else-if="tab === '上传'" :rows="config.uploadSettings" upload/>
          <template v-else-if="tab === '消息'">
            <Outputs :rows="config.messageSettings"/>
            <details>
              <summary>默认消息模板</summary>
              <el-input type="textarea" v-model="config.notificationTemplate" :rows="6"/>
            </details>
          </template>
          <Basic v-else-if="tab === '常规'" :config="config"/>
          <template v-else-if="tab === '登录'">
            <LoginConfig :config="config"/>
            <el-popconfirm title="退出登录并放弃未保存的修改？" @confirm="logout">
              <template #reference><el-button type="danger" plain>退出登录</el-button></template>
            </el-popconfirm>
          </template>
          <Backup v-else-if="tab === '备份'" v-model:busy="importing"/>
          <div v-else>
            <h3>ANI-RSS {{ config.version }}</h3>
            <p v-if="config.buildInfo" class="build">{{ config.buildInfo }}</p>
          </div>
        </div>
        <el-empty v-else-if="!loading" description="设置读取失败"><el-button @click="show">重试</el-button></el-empty>
      </el-scrollbar>
      <div class="action">
        <el-button :disabled="saving" @click="open = false">取消</el-button>
        <el-button :loading="saving" :disabled="!config" type="primary" @click="saveConfig">保存设置</el-button>
      </div>
    </div>
  </el-dialog>
</template>

<script setup>
import {computed, ref} from 'vue'
import {ElMessage} from 'element-plus'
import CryptoJS from 'crypto-js'
import Download from '@/config/Download.vue'
import Basic from '@/config/Basic.vue'
import LoginConfig from '@/config/LoginConfig.vue'
import Outputs from '@/config/Outputs.vue'
import Trackers from '@/config/basic/Trackers.vue'
import Rss from '@/config/basic/Rss.vue'
import Backup from '@/config/basic/Backup.vue'
import {missingFields} from '@/js/config.js'
import {authorization} from '@/js/global.js'
import * as http from '@/js/http.js'

const tabs = ['qBittorrent', 'RSS 模板', '上传', '消息', '常规', '登录', '备份', '版本']
const config = ref(), scroll = ref(), tab = ref(tabs[0])
const open = ref(false), loading = ref(false), submitting = ref(false), importing = ref(false)
const saving = computed(() => submitting.value || importing.value)

async function show() {
  if (loading.value || saving.value) return
  tab.value = tabs[0]
  open.value = loading.value = true
  config.value = undefined
  try {
    const {data} = await http.config()
    data.uploadSettings ??= []
    data.messageSettings ??= []
    config.value = data
  } catch {
    config.value = undefined
  } finally {
    loading.value = false
  }
}

async function saveConfig() {
  if (saving.value || !config.value) return
  const data = JSON.parse(JSON.stringify(config.value))
  for (const [key, name] of [['uploadSettings', '上传'], ['messageSettings', '消息']]) {
    const enabled = data[key].filter(row => row.enable)
    const issue = enabled.length > 1 ? '只能启用一条配置' : enabled.length && missingFields(enabled[0], name === '上传')
    if (issue) {
      tab.value = name
      return ElMessage.warning(name + ' · ' + issue)
    }
  }
  data.login.username = data.login.username.trim()
  const password = data.login.password.trim()
  data.login.password = password ? CryptoJS.MD5(password).toString() : ''
  submitting.value = true
  try {
    const result = await http.setConfig(data)
    ElMessage.success(result.message)
    open.value = false
    window.$reLoadList()
  } catch {
    ElMessage.warning('保存失败，编辑内容已保留')
  } finally {
    submitting.value = false
  }
}

async function logout() {
  if (saving.value) return
  submitting.value = true
  try {
    await http.releasePlayback()
  } catch {
    ElMessage.warning('未能清除播放权限，请关闭浏览器会话')
  } finally {
    authorization.value = ''
    location.reload()
  }
}
defineExpose({show})
</script>

<style scoped>
.build { white-space: pre-line; font-family: monospace; }
.pane { padding: 6px 10px; overflow-wrap: anywhere; }
.action { display: flex; justify-content: end; margin-top: 16px; }
</style>
