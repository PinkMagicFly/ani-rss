<template>
  <el-dialog v-if="open" v-model="open" title="修改订阅" center
             :show-close="!saving" :close-on-click-modal="!saving" :close-on-press-escape="!saving">
    <Ani :ani="ani" @callback="save"/>
  </el-dialog>
</template>

<script setup>
import {ref} from 'vue'
import {ElMessage, ElMessageBox} from 'element-plus'
import Ani from './Ani.vue'
import {subscriptionData} from '@/js/ani.js'
import * as http from '@/js/http.js'

const open = ref(false), saving = ref(false), ani = ref()

async function save(done) {
  if (saving.value) return
  saving.value = true
  const edited = ani.value
  const draft = JSON.parse(JSON.stringify(edited))
  try {
    const {data} = await http.downloadPath(draft)
    let move = false
    if (data.change) {
      const decision = await ElMessageBox.confirm('新位置为 ' + data.downloadPath + '。是否移动整个已下载文件夹？',
          '下载位置已更改', {confirmButtonText: '移动', cancelButtonText: '不移动', distinguishCancelAndClose: true})
          .catch(action => action)
      if (decision === 'close') return
      move = decision === 'confirm'
      if (move) await ElMessageBox.confirm('确认移动整个文件夹？', '移动文件', {type: 'warning'})
    }
    const result = await http.setAni(move, draft)
    ElMessage.success(result.message)
    window.$reLoadList()
    open.value = false
  } catch (error) {
    if (!edited.formBatch || !error.message?.includes('订阅规则已更新')) return
    try {
      const {data} = await http.downloadRules({id: edited.id, formBatch: edited.formBatch,
        ruleRevision: edited.ruleRevision, changes: []})
      const {submitted, conflict, ...rules} = data
      Object.assign(edited, rules)
      ElMessage.warning('最新禁令已载入，其他编辑已保留，请核对后重新保存')
    } catch {
      ElMessage.warning('未能同步禁令，请重试')
    }
  } finally {
    saving.value = false
    done()
  }
}

function show(item) {
  if (saving.value) return
  ani.value = JSON.parse(JSON.stringify(subscriptionData(item)))
  ani.value.totalEpisodeNumberLocked ??= false
  open.value = true
}

defineExpose({show})
</script>
