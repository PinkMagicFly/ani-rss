<template>
  <template v-if="notificationConfig['notificationType'] === 'OPEN_LIST_UPLOAD'">
    <el-form-item label="Host">
      <el-input v-model="notificationConfig['openListUploadHost']" @input="notificationConfig.openListUploadNoOverwriteConfirmed = false" placeholder="http://127.0.0.1:5244"/>
    </el-form-item>
    <el-form-item label="ApiKey">
      <el-input type="password" show-password v-model="notificationConfig['openListUploadApiKey']" placeholder="openlist-xxxxxx"/>
    </el-form-item>
    <el-form-item label="上传位置">
      <el-input
          v-model="notificationConfig['openListUploadPath']" @input="notificationConfig.openListUploadNoOverwriteConfirmed = false"
          placeholder="/115/Media/番剧/${title}/Season ${season}"/>
    </el-form-item>
    <el-form-item label="上传位置 (剧场版)">
      <el-input
          v-model="notificationConfig['openListUploadOvaPath']" @input="notificationConfig.openListUploadNoOverwriteConfirmed = false"
          placeholder="/115/Media/剧场版/${title}"/>
    </el-form-item>
    <el-form-item label="本地路径前缀">
      <el-input
          v-model="notificationConfig['openListUploadLocalPathPrefix']" @input="notificationConfig.openListUploadNoOverwriteConfirmed = false"
          placeholder="/downloads"/>
    </el-form-item>
    <el-form-item label="OpenList 本地挂载">
      <el-input
          v-model="notificationConfig['openListUploadLocalOpenListPathPrefix']" @input="notificationConfig.openListUploadNoOverwriteConfirmed = false"
          placeholder="/local"/>
    </el-form-item>
    <el-form-item label="同名保护">
      <el-checkbox v-model="notificationConfig.openListUploadNoOverwriteConfirmed">
        已核实目标存储拒绝覆盖同名文件
      </el-checkbox>
      <el-text size="small">未确认时只登记任务。确认并保存后，可在下载页逐文件重试。请在更换目标存储后重新核实。</el-text>
    </el-form-item>
  </template>
</template>

<script setup>
let props = defineProps(['notificationConfig', 'config'])
</script>
