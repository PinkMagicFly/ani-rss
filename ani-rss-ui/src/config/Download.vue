<template>
  <el-form label-width="auto"
           class="download-form"
           @submit="(event)=>{
                    event.preventDefault()
                   }">
    <el-alert v-if="!config.downloadToolType || !config.downloadToolHost" type="warning" :closable="false"
              title="请配置 qBittorrent 地址与登录信息，测试通过后保存。未配置时无法投递。"/>
    <el-form-item label="下载器">
      <el-switch v-model="config.downloadToolType" active-value="qBittorrent" inactive-value="" active-text="qBittorrent"/>
      <el-text v-if="!config.downloadToolType" type="warning">停用并保存会清空连接信息</el-text>
    </el-form-item>
    <template v-if="config.downloadToolType">
      <el-form-item label="地址">
        <el-input v-model:model-value="props.config.downloadToolHost" placeholder="http://192.168.1.x:8080"/>
      </el-form-item>
      <el-form-item label="用户名">
        <el-input v-model:model-value="props.config.downloadToolUsername" placeholder="username"
                  autocomplete="new-password">
          <template #prefix>
            <el-icon class="el-input__icon">
              <User/>
            </el-icon>
          </template>
        </el-input>
      </el-form-item>
      <el-form-item label="密码">
        <el-input v-model:model-value="props.config.downloadToolPassword" placeholder="password" show-password
                  autocomplete="new-password">
          <template #prefix>
            <el-icon class="el-input__icon">
              <Key/>
            </el-icon>
          </template>
        </el-input>
      </el-form-item>
      <el-form-item>
        <el-button @click="downloadLoginTest" bg text :loading="downloadLoginTestLoading" icon="Odometer">测试登录</el-button>
      </el-form-item>
    </template>
    <el-form-item label="同时下载限制">
      <div>
        <el-input-number v-model:model-value="props.config.downloadCount" :min="0"/>
        <div>
          设为 0 时不限制
        </div>
      </div>
    </el-form-item>
    <el-form-item label="延迟下载">
      <el-input-number v-model:model-value="props.config.delayedDownload" :min="0">
        <template #suffix>
          <span>分钟</span>
        </template>
      </el-input-number>
    </el-form-item>
    <el-collapse v-model="activeName">
      <el-collapse-item name="qBittorrent" title="qBittorrent 设置">
        <QBittorrent v-if="activeName.indexOf('qBittorrent') > -1" :config="props.config"/>
      </el-collapse-item>
    </el-collapse>
  </el-form>
</template>

<script setup>
import {ref} from "vue";
import {ElMessage, ElText} from "element-plus";
import {Key, User} from "@element-plus/icons-vue";
import QBittorrent from "@/config/download/qBittorrent.vue";
import * as http from "@/js/http.js";

const downloadLoginTestLoading = ref(false)
const downloadLoginTest = () => {
  if (downloadLoginTestLoading.value) return
  downloadLoginTestLoading.value = true
  http.downloadLoginTest(props.config)
      .then(res => {
        ElMessage.success(res.message)
      })
      .catch(() => ElMessage.warning('请核对 qBittorrent 地址与账号'))
      .finally(() => {
        downloadLoginTestLoading.value = false
      })
}

let activeName = ref([])

let props = defineProps(['config'])
</script>

<style scoped>
.download-form {
  width: 100%;
}

</style>
