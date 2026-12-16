<script setup>
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import ReaderSearchBar from './ReaderSearchBar.vue'
import { highlightReaderRange } from '../utils/readerSearchHighlight.js'
import { addMarkdownMatches, markdownMatchAt, markdownMatchRange, markdownSearchPattern, markdownTextRuns } from '../utils/markdownReaderSearch.js'

const props = defineProps({
  artifact: { type: Object, required: true },
  sections: { type: Array, required: true },
  mode: { type: String, required: true },
  preview: { type: Object, default: null },
  openSourceSection: { type: Function, required: true },
})
const searchBar = ref(null)
const query = ref('')
const matches = shallowRef(null)
const current = ref(0)
const searching = ref(false)
const error = ref('')
const status = computed(() => {
  if (!query.value.trim()) return ''
  if (error.value) return error.value
  if (searching.value) return '查找中…'
  return matches.value?.total ? `${current.value + 1} / ${matches.value.total}` : '无匹配'
})
let generation = 0
let navigation = 0
let timer
let cachedText = new Map()
let clearHighlight = () => {}

function highlight(run, start, length) {
  const range = markdownMatchRange(run, start, length)
  if (!range) return null
  clearHighlight = highlightReaderRange(range, range.startContainer.parentElement?.closest('.reader-dialog'), 'learnhub-md-search').clear
  return range
}

async function showMatch(index) {
  const match = matches.value && markdownMatchAt(matches.value, index)
  if (!match) return
  const visit = ++navigation
  current.value = index
  clearHighlight()
  if (props.mode === 'source') {
    const root = await props.openSourceSection(match.section)
    if (!root || visit !== navigation) return
    const range = highlight({ nodes: [...root.childNodes] }, match.start, query.value.trim().length)
    if (range) root.scrollTop += range.getBoundingClientRect().top - root.getBoundingClientRect().top - root.clientTop
  } else {
    await props.preview?.jumpToSearchMatch(match.section, root => {
      if (!root || visit !== navigation) return null
      return highlight(markdownTextRuns(root)[match.group], match.start, query.value.trim().length)
    })
  }
}

function move(step) {
  const total = matches.value?.total
  if (total) void showMatch((current.value + step + total) % total)
}

function findText(text) {
  return searchBar.value?.findText(text)
}
defineExpose({ findText })

function sectionTexts(index) {
  if (props.mode === 'source') {
    const section = props.sections[index]
    return [section ? props.artifact.markdown.slice(section.offset, section.end) : props.artifact.markdown]
  }
  if (!cachedText.has(index)) {
    const root = props.preview.searchSection(index)
    cachedText.set(index, markdownTextRuns(root).map(run => run.text))
  }
  return cachedText.get(index)
}

async function find(term, token) {
  try {
    const result = { total: 0, groups: [] }
    const pattern = markdownSearchPattern(term)
    let since = performance.now()
    for (let i = 0; i < (props.sections.length || 1); i++) {
      if (token !== generation) return
      addMarkdownMatches(result, i, sectionTexts(i), pattern)
      if (performance.now() - since > 12) {
        await new Promise(resolve => setTimeout(resolve, 0))
        since = performance.now()
      }
    }
    if (token !== generation) return
    matches.value = result
    searching.value = false
    if (result.total) await showMatch(0)
  } catch {
    if (token === generation) {
      searching.value = false
      error.value = '查找失败'
    }
  }
}

watch([query, () => props.mode, () => props.artifact, () => props.preview], ([value, mode, artifact], previous) => {
  if (artifact !== previous?.[2]) cachedText.clear()
  const token = ++generation
  navigation++
  clearTimeout(timer)
  clearHighlight()
  clearHighlight = () => {}
  matches.value = null
  current.value = 0
  error.value = ''
  const term = value.trim()
  searching.value = !!term
  if (term && (mode === 'source' || props.preview)) timer = setTimeout(() => find(term, token), 120)
}, { flush: 'sync' })

onBeforeUnmount(() => {
  generation++
  navigation++
  clearTimeout(timer)
  clearHighlight()
})
</script>

<template>
  <ReaderSearchBar ref="searchBar" v-model="query" label="结构化 MD 全文"
    :status="status" :can-move="!!matches?.total" @move="move" @first="showMatch(0)" />
</template>
