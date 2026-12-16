<script setup>
import { computed, ref, watch } from 'vue'
import ReaderSearchBar from './ReaderSearchBar.vue'

const props = defineProps({ reader: { type: Object, default: null } })
const searchBar = ref(null)
const query = ref('')
const count = ref(0)
const current = ref(0)
const searching = ref(false)
const error = ref('')
let navigation

const status = computed(() => {
  if (!query.value.trim()) return ''
  if (!props.reader?.searchReady) return props.reader?.searchEmptyMessage || ''
  if (error.value) return error.value
  if (searching.value) return '查找中…'
  if (count.value) return `${current.value + 1} / ${count.value}`
  return props.reader?.searchEmptyMessage || '无匹配'
})

async function showMatch(index) {
  navigation?.abort()
  const controller = new AbortController()
  navigation = controller
  current.value = index
  error.value = ''
  try {
    await props.reader.showOriginalMatch(index, controller.signal)
  } catch (cause) {
    if (!controller.signal.aborted) error.value = cause?.message || '无法定位匹配文字'
  }
}

function move(step) {
  if (count.value) void showMatch((current.value + step + count.value) % count.value)
}

function findText(text) {
  return searchBar.value?.findText(text)
}
defineExpose({ findText })

watch([query, () => props.reader, () => props.reader?.searchReady], ([value, reader, ready], _, onCleanup) => {
  count.value = 0
  current.value = 0
  error.value = ''
  const term = value.trim()
  searching.value = !!term
  if (!term || !ready) return
  const controller = new AbortController()
  const timer = setTimeout(async () => {
    try {
      const total = await reader.searchOriginal(term, controller.signal)
      if (controller.signal.aborted) return
      count.value = total
      searching.value = false
      if (total) await showMatch(0)
    } catch (cause) {
      if (controller.signal.aborted) return
      searching.value = false
      error.value = cause?.message || '查找失败'
    }
  }, 120)
  onCleanup(() => {
    clearTimeout(timer)
    controller.abort()
    navigation?.abort()
    reader.clearOriginalSearch()
  })
}, { flush: 'sync' })
</script>

<template>
  <ReaderSearchBar ref="searchBar" v-model="query" label="原文全文" :disabled="!reader?.searchReady"
    :status="status" :can-move="count > 0" @move="move" @first="showMatch(0)" />
</template>
