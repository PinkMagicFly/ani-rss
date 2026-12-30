<template>
  <p class="hint">{{ upload ? '仅处理开启自动上传的订阅。已有任务重试沿用创建时的目标。'
    : '仅向开启通知的订阅发送所选事件。重发消息不会触发上传。' }}</p>
  <el-empty v-if="!rows.length" :image-size="65" :description="name + ' 未配置'"/>
  <el-form v-for="(row, index) in rows" :key="index" label-position="top" @submit.prevent>
    <div class="tools">
      <strong>{{ name }} · {{ index + 1 }}</strong>
      <el-switch v-model="row.enable" active-text="启用"/>
      <el-popconfirm title="删除这条配置？保存设置后生效。" @confirm="rows.splice(index, 1)">
        <template #reference><el-button type="danger" link>删除</el-button></template>
      </el-popconfirm>
    </div>
    <el-alert v-if="missingFields(row, upload)" type="warning" :closable="false" :title="missingFields(row, upload)"/>
    <el-form-item label="备注"><el-input v-model="row.comment"/></el-form-item>
    <template v-if="upload">
      <el-form-item label="本机地址"><el-input v-model="row.openListUploadHost" placeholder="http://127.0.0.1:5244"/></el-form-item>
      <el-form-item label="API Key"><el-input v-model="row.openListUploadApiKey" show-password autocomplete="new-password"/></el-form-item>
      <el-checkbox v-model="row.openListUploadNoOverwriteConfirmed">已核实目标存储拒绝同名覆盖</el-checkbox>
      <p v-if="!row.openListUploadNoOverwriteConfirmed">未确认时仅登记文件，暂停新复制。</p>
      <details>
        <summary>高级设置 · 目录与映射 {{ row.openListUploadPath ? '已设置' : '待配置' }}</summary>
        <el-form-item label="上传目录"><el-input v-model="row.openListUploadPath"/></el-form-item>
        <el-form-item label="剧场版上传目录"><el-input v-model="row.openListUploadOvaPath"/></el-form-item>
        <el-form-item label="下载路径前缀"><el-input v-model="row.openListUploadLocalPathPrefix" placeholder="/downloads"/></el-form-item>
        <el-form-item label="挂载路径前缀"><el-input v-model="row.openListUploadLocalOpenListPathPrefix" placeholder="/local"/></el-form-item>
      </details>
    </template>
    <template v-else>
      <el-form-item label="版本">
        <el-radio-group v-model="row.serverChanType">
          <el-radio-button value="SERVER_CHAN">Server酱</el-radio-button>
          <el-radio-button value="SERVER_CHAN_3">Server酱³</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item v-if="row.serverChanType === 'SERVER_CHAN_3'" label="API URL">
        <el-input v-model="row.serverChan3ApiUrl" show-password autocomplete="new-password"/>
      </el-form-item>
      <el-form-item v-else label="SendKey"><el-input v-model="row.serverChanSendKey" show-password autocomplete="new-password"/></el-form-item>
      <el-form-item label="消息事件">
        <el-checkbox-group v-model="row.statusList">
          <el-checkbox v-for="(label, key) in events" :key="key" :value="key">{{ label }}</el-checkbox>
        </el-checkbox-group>
      </el-form-item>
      <el-form-item label="通知模板"><el-input v-model="row.notificationTemplate" type="textarea"/></el-form-item>
      <el-form-item label="事件标题"><el-switch v-model="row.serverChanTitleAction"/></el-form-item>
      <el-form-item label="失败重试次数"><el-input-number v-model="row.retry" :min="0" :max="100"/></el-form-item>
    </template>
    <el-button :disabled="busy" @click="test(row)">{{ upload ? '检查地址与密钥格式' : '发送测试消息' }}</el-button>
  </el-form>
  <el-button type="primary" plain :disabled="busy" @click="add">添加{{ name }}</el-button>
</template>

<script setup>
import {ref, computed} from 'vue'
import {ElMessage} from 'element-plus'
import {events, missingFields} from '@/js/config.js'
import {newNotification, testNotification} from '@/js/http.js'

const props = defineProps({rows: Array, upload: Boolean})
const name = computed(() => props.upload ? 'OpenList 上传' : 'Server酱消息')
const busy = ref(false)

async function add() {
  if (busy.value) return
  busy.value = true
  try {
    props.rows.push(props.upload ? {enable: false, retry: 3, openListUploadNoOverwriteConfirmed: false}
        : (await newNotification()).data)
  } catch {
    ElMessage.warning('未能读取默认设置')
  } finally {
    busy.value = false
  }
}

async function test(row) {
  if (busy.value) return
  busy.value = true
  try {
    const result = await testNotification({...row, notificationType: props.upload ? 'OPEN_LIST_UPLOAD' : 'SERVER_CHAN'})
    ElMessage.success(result.message || '测试成功')
  } catch {
    ElMessage.warning('请核对连接和认证信息')
  } finally {
    busy.value = false
  }
}
</script>

<style scoped>
.hint { margin-bottom: 14px; line-height: 1.65; }
.tools { display: flex; gap: 14px; align-items: center; flex-wrap: wrap; }
.el-form { padding: 12px 16px; border: 1px solid var(--el-border-color); border-radius: 12px; margin-bottom: 16px; }
.el-form-item { margin: 10px 0; }
</style>
