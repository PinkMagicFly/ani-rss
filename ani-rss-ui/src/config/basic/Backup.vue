<template>
  <p>备份包含已保存的设置、订阅、任务和认证信息，请妥善保管。未保存的编辑不会导出。</p>
  <input ref="file" hidden type="file" accept=".zip" @change="restore">
  <el-button :disabled="busy" @click="download">导出设置</el-button>
  <el-button :disabled="busy" @click="file.click()">导入设置</el-button>
</template>
<script setup>
import {ref} from 'vue'
import {ElMessage, ElMessageBox} from 'element-plus'
import {authorization} from '@/js/global.js'
import {importConfig} from '@/js/http.js'

const file = ref()
const busy = defineModel('busy')
async function restore() {
  const selected = file.value.files[0]
  file.value.value = ''
  if (!selected || busy.value) return
  busy.value = true
  try {
    await ElMessageBox.confirm(`备份文件 ${selected.name}（文件修改时间 ${new Date(selected.lastModified).toLocaleString()}）。请核对备份时间点。导入会覆盖现有设置、订阅和任务，可能恢复已删除的记录，未保存的编辑也会丢失。`, '确认导入备份？',
        {type: 'warning', confirmButtonText: '确认导入'})
    const result = await importConfig(selected)
    if (result.code !== 200) return ElMessage.error('导入失败，请检查备份和版本')
    location.reload()
  } catch (error) {
    if (error instanceof Error) ElMessage.error('导入失败')
  } finally {
    busy.value = false
  }
}
async function download() {
  if (busy.value) return
  busy.value = true
  try {
    const response = await fetch('api/exportConfig', {headers: {Authorization: authorization.value}})
    if (!response.ok || response.headers.get('content-type')?.includes('json')) throw new Error()
    const link = document.createElement('a')
    link.href = URL.createObjectURL(await response.blob())
    link.download = 'ani-rss-backup.zip'
    link.click()
    setTimeout(() => URL.revokeObjectURL(link.href), 1000)
  } catch {
    ElMessage.error('备份导出失败')
  } finally {
    busy.value = false
  }
}
</script>
<style scoped>
p { margin-bottom: 20px; line-height: 1.8; }
</style>
