<template>
  <el-collapse accordion>
    <el-collapse-item title="添加订阅"><Add :config="config"/></el-collapse-item>
    <el-collapse-item title="全局排除"><Exclude :exclude="config.exclude" show-text/></el-collapse-item>
    <el-collapse-item title="页面设置"><Page :config="config"/></el-collapse-item>
    <el-collapse-item title="服务地址、日志和自动备份"><Other :config="config"/></el-collapse-item>
  </el-collapse>
  <details>
    <summary>高级设置 · {{ summary }}</summary>
    <el-form label-width="auto" @submit.prevent>
      <el-form-item label="下载目录"><el-input v-model="config.downloadPathTemplate"/></el-form-item>
      <el-form-item label="剧场版目录"><el-input v-model="config.ovaDownloadPathTemplate"/></el-form-item>
      <el-form-item label="标签"><CustomTags :config="config"/></el-form-item>
    </el-form>
    <Rename :config="config"/>
    <Proxy :config="config"/>
  </details>
</template>
<script setup>
import {computed} from 'vue'
import Page from './basic/Page.vue'
import Add from './basic/Add.vue'
import Rename from './basic/Rename.vue'
import Other from './basic/Other.vue'
import CustomTags from './CustomTags.vue'
import Proxy from './Proxy.vue'
import Exclude from './Exclude.vue'

const props = defineProps(['config'])
const summary = computed(() => {
  const c = props.config
  return ['下载目录', c.rename && '重命名已启用', c.customTags?.length && '标签 ' + c.customTags.length,
    c.proxy && '代理已启用'].filter(Boolean).join(' · ')
})
</script>
