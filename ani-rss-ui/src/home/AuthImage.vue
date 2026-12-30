<template>
  <img :src="url || undefined" referrerpolicy="no-referrer">
</template>
<script setup>
import {ref, watch} from 'vue'
import {authorization} from '@/js/global.js'

const props = defineProps({src: String})
const url = ref()
watch(() => props.src, async (src, _, cleanup) => {
  url.value = undefined
  if (!src) return
  const controller = new AbortController()
  cleanup(() => {
    controller.abort()
    if (url.value) URL.revokeObjectURL(url.value)
  })
  try {
    const response = await fetch(src, {signal: controller.signal, headers: {Authorization: authorization.value}})
    if (!response.ok) return
    const blob = await response.blob()
    if (!controller.signal.aborted) url.value = URL.createObjectURL(blob)
  } catch {
    // Missing covers and cancelled requests leave the title available as alt text.
  }
}, {immediate: true})
</script>
