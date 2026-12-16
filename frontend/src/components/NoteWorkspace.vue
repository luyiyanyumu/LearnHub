<script setup>
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, provide, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import NoteTabs from './NoteTabs.vue'
import { useReaderTabs } from '../composables/useReaderTabs.js'
import { noteApi } from '../api'
import { AGENT_NOTE_UPDATED_EVENT, matchesOpenNote } from '../utils/agentNoteEdit'
import {
  noteTabs, openNoteRoute, findNoteRouteTab, updateNoteTab, closeNoteTab,
  isNoteEditorRoute, newNoteDraftQuery, noteTabRoute,
} from '../composables/useNoteTabs.js'

const NoteEdit = defineAsyncComponent(() => import('../views/NoteEdit.vue'))
const FileLibrary = defineAsyncComponent(() => import('../views/FileLibrary.vue'))
defineProps({ topNavigation: Boolean })
const route = useRoute()
const router = useRouter()
const closingKey = ref('')
const visitedKeys = ref(new Set())
const editors = new Map()
const titleRequests = new Map()
const isEditor = computed(() => isNoteEditorRoute(route))
const activeTab = computed(() => isEditor.value ? findNoteRouteTab(route) : null)
const { files, fileListQuery, activeFile, forgetFile } = useReaderTabs(route)
const fileListRevision = ref(0)
const notesQuery = ref({})
const activeKey = computed(() => activeTab.value?.key || activeFile.value?.key || '')
const tabs = computed(() => [...noteTabs.value, ...files.value])
const mountedTabs = computed(() => noteTabs.value.filter(tab => visitedKeys.value.has(tab.key)))

watch(() => route.fullPath, () => {
  const tab = openNoteRoute(route)
  if (tab) visitedKeys.value = new Set([...visitedKeys.value, tab.key])
  if (route.path === '/notes') notesQuery.value = folderQuery(route.query)
}, { immediate: true })

function folderQuery(query) {
  if (query.view === 'all') return { view: 'all' }
  return query.folderId != null ? { folderId: query.folderId } : {}
}

function tabRoute(tab) {
  return tab.kind === 'file' ? { path: '/files', query: { ...fileListQuery.value, read: tab.id } } : noteTabRoute(tab)
}

function openFile(row, view) {
  const id = String(row.id)
  return router.push({ path: '/files', query: { ...fileListQuery.value, read: id, ...(view && { readerView: view }) } })
}

provide('learnhubReaderWorkspace', {
  openFile, forgetFile, fileListRevision,
  invalidateList() { fileListRevision.value++ },
})

async function refreshUnvisitedTabTitle(event) {
  const tab = noteTabs.value.find(item => matchesOpenNote(item.id, event.detail?.noteId))
  if (!tab || visitedKeys.value.has(tab.key)) return
  const request = Symbol()
  titleRequests.set(tab, request)
  try {
    const latest = await noteApi.detail(tab.id, { silentError: true })
    if (titleRequests.get(tab) === request && noteTabs.value.includes(tab) && !visitedKeys.value.has(tab.key)) {
      updateNoteTab(tab.key, { title: latest?.title })
    }
  } catch { /* The editor loads the current title when the user opens this tab. */ }
  finally { if (titleRequests.get(tab) === request) titleRequests.delete(tab) }
}

onMounted(() => window.addEventListener(AGENT_NOTE_UPDATED_EVENT, refreshUnvisitedTabTitle))
onBeforeUnmount(() => {
  window.removeEventListener(AGENT_NOTE_UPDATED_EVENT, refreshUnvisitedTabTitle)
  titleRequests.clear()
})

function setEditor(key, editor) {
  if (editor) editors.set(key, editor)
  else editors.delete(key)
}

function selectTab(key) {
  const tab = tabs.value.find(tab => tab.key === key)
  if (tab && key !== activeKey.value) return router.push(tabRoute(tab))
}

function listRoute(tab = activeTab.value) {
  return { path: '/notes', query: tab ? folderQuery(tab.query) : notesQuery.value }
}

function newTab() {
  return router.push({ path: '/notes/new', query: newNoteDraftQuery(listRoute().query), hash: '' })
}

async function closeTab(key) {
  if (closingKey.value) return
  const tab = tabs.value.find(tab => tab.key === key)
  if (!tab) return
  closingKey.value = key
  try {
    const editor = editors.get(key)
    if (editor?.prepareTabClose && !(await editor.prepareTabClose())) return
    // The user may select another tab while the unsaved-change dialog is open.
    // Only navigate if the closing tab is still the active one now.
    if (activeKey.value === key) {
      const index = tabs.value.findIndex(item => item.key === key)
      const next = tabs.value[index + 1] || tabs.value[index - 1]
      const fallback = tab.kind === 'file' ? { path: '/files', query: fileListQuery.value } : listRoute(tab)
      const failed = await router.replace(next ? tabRoute(next) : fallback)
      if (failed) return
    }
    if (tab.kind === 'file') return forgetFile(tab.id)
    closeNoteTab(key)
    visitedKeys.value = new Set([...visitedKeys.value].filter(item => item !== key))
  } finally { closingKey.value = '' }
}
</script>

<template>
  <section class="note-workspace">
    <NoteTabs :tabs="tabs" :active-key="activeKey" :closing-key="closingKey" :list-path="route.path" :top-navigation="topNavigation"
      @select="selectTab" @close="closeTab" @new="newTab" @list="router.push(listRoute())"
      @files="router.push({ path: '/files', query: fileListQuery })">
      <slot name="navigation" :notes="listRoute()" :files="{ path: '/files', query: fileListQuery }" />
      <template #actions><slot name="actions" /></template>
    </NoteTabs>
    <div class="note-workspace-editors" v-show="isEditor">
      <div v-for="tab in mountedTabs" :key="tab.key" v-show="activeKey === tab.key" :id="`note-panel-${encodeURIComponent(tab.key)}`" role="tabpanel" :aria-labelledby="`note-tab-${encodeURIComponent(tab.key)}`" class="note-editor-panel">
        <NoteEdit
          :ref="editor => setEditor(tab.key, editor)"
          :note-id="tab.id"
          :note-query="tab.query"
          :tab-key="tab.key"
          :active="activeKey === tab.key"
          @tab-state="state => updateNoteTab(tab.key, state)"
        />
      </div>
    </div>
    <div v-for="tab in files" :key="tab.key" v-show="activeKey === tab.key"
      :id="`note-panel-${encodeURIComponent(tab.key)}`" role="tabpanel"
      :aria-labelledby="`note-tab-${encodeURIComponent(tab.key)}`" class="workspace-reader">
      <FileLibrary v-if="tab.route" :reader-session="tab.route" :active="activeKey === tab.key"
        @reader-view="view => tab.view = view" @reader-position="position => tab.position = position"
        @reader-title="title => tab.title = title" @close-reader="closeTab(tab.key)" />
    </div>
    <div v-if="!isEditor" v-show="!activeFile" class="workspace-page"><slot /></div>
  </section>
</template>

<style scoped>
.note-workspace { display: flex; flex-direction: column; flex: 1; min-width: 0; min-height: 0; }
.workspace-page, .workspace-reader { flex: 1; min-height: 0; min-width: 0; overflow: auto; }
.workspace-reader { overflow: hidden; }
.note-workspace-editors, .note-editor-panel { flex: 1; min-height: 0; height: 100%; }
.note-workspace-editors { overflow: auto; }
</style>
