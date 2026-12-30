<template>
  <el-dialog v-model="dialogVisible" :title="playItem.name" center @close="onClose">
    <div
        class="flex-center content" v-loading="loading">
      <Artplayer :playItem="playItem" v-if="dialogVisible && !loading"/>
    </div>
  </el-dialog>
</template>
<script setup>

import {ref} from "vue";
import Artplayer from "./Artplayer.vue";

import * as http from "@/js/http.js";

let loading = ref(false);
let dialogVisible = ref(false)
let playItem = ref({})

const media = filename => new URL('api/file?filename=' + encodeURIComponent(filename), location.href).href
let show = (pi) => {
  playItem.value = {...pi};
  playItem.value.src = media(pi.filename)
  playItem.value.subtitles = (pi.subtitles || []).map(sub => ({...sub, url: media(sub.url)}))
  const current = playItem.value

  loading.value = true;
  // 获取内封字幕
  http.getSubtitles(playItem.value.filename)
      .then(res => {
        if (current !== playItem.value) return
        for (let sub of res.data) {
          const blob = new Blob([sub.content], {type: "text/plain"});
          sub.url = URL.createObjectURL(blob);
          playItem.value.subtitles.push(sub)
        }
      })
      .catch(() => { /* External subtitles still work. */ })
      .finally(() => {
        if (current === playItem.value) loading.value = false
      });
  dialogVisible.value = true
}

defineExpose({
  show
})

let onClose = () => {
  dialogVisible.value = false
  for (const sub of playItem.value.subtitles || []) {
    if (sub.url.startsWith('blob:')) URL.revokeObjectURL(sub.url)
  }
  playItem.value = {}
}
</script>

<style scoped>
.content {
  width: 100%;
  max-height: 500px;
  min-height: 200px;
}
</style>
