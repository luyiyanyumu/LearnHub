<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { NodeViewWrapper, nodeViewProps } from '@tiptap/vue-3'
import { EditorState, Compartment, Transaction } from '@codemirror/state'
import { EditorView, keymap, lineNumbers } from '@codemirror/view'
import { defaultKeymap, history, historyKeymap, indentWithTab } from '@codemirror/commands'
import { bracketMatching, syntaxHighlighting, defaultHighlightStyle } from '@codemirror/language'
import { ArrowDown, ArrowUp, Check, DocumentCopy, Edit, FullScreen, RefreshRight, Share, VideoPlay, View } from '@element-plus/icons-vue'
import HtmlDemoPreview from './HtmlDemoPreview.vue'
import { closeHistory } from '@tiptap/pm/history'
import NoteDiagramPreview from './NoteDiagramPreview.vue'
import { noteDiagramKind, parseNoteDiagram } from '../utils/noteDiagramCodec.js'
import { prepareDiagram } from '../utils/noteDiagramEditor.js'
import { codeBlockChange, codeBlockDocument } from '../utils/codeBlockViewState.js'
import { createCodeBlockViewport } from '../utils/codeBlockViewport.js'
import { highlightCodeBlockLines, loadCodeBlockLanguage } from '../utils/codeBlockHighlight.js'
import { TERMINAL_CODE_LANGUAGES, detectTerminalCodeLanguage, terminalCodeLanguage } from '../utils/terminalCodeLanguages.js'

const props = defineProps(nodeViewProps)
const host = ref(null)
const view = shallowRef(null)
const languageSelect = ref(null)
const diagramPreview = ref(null)
const studio = shallowRef(null)
const diagramTitle = computed(() => {
  const kind = noteDiagramKind(props.node.attrs.code)
  return kind === 'mindmap' ? '思维导图' : kind === 'flowchart' ? '流程图' : 'Mermaid 图表'
})
const diagram = computed(() => {
  if (!isMermaid.value || showSource.value || collapsed.value || !previewActive.value) return null
  const model = parseNoteDiagram(props.node.attrs.code)
  return model && prepareDiagram(model)
})
function openDiagram(editable, initial) {
  if (!diagram.value) return diagramPreview.value?.openViewer()
  if (editable && readonly) return
  studio.value = { model: diagram.value, editable, initial, original: props.node.attrs.code }
}
function commitDiagram(code) {
  const editor = props.editor
  if (!studio.value?.editable || readonly || disposed || !previewActive.value || editor.isDestroyed || !editor.isEditable) return false
  const pos = props.getPos()
  if (!Number.isInteger(pos)) return false
  const current = editor.state.doc.nodeAt(pos)
  if (current?.type.name !== props.node.type.name || current.attrs.language !== props.node.attrs.language || current.attrs.code !== studio.value.original || !isMermaid.value) return false
  const tr = editor.state.tr.setNodeMarkup(pos, undefined, { ...current.attrs, code })
  editor.view.dispatch(closeHistory(tr))
  editor.view.dispatch(closeHistory(editor.state.tr).setMeta('addToHistory', false))
  return true
}
const controlsMounted = ref(false)
const languageOptionsMounted = ref(false)
const previewActive = ref(true)
const sourceLines = computed(() => codeBlockDocument(props.node.attrs.code).split('\n'))
const highlightedLines = shallowRef(null)
const collapsed = ref(false)
const copied = ref(false)
const mermaidMode = ref('preview')
const isMermaid = computed(() => String(props.node.attrs.language || '').toLowerCase() === 'mermaid')
const isHtml = computed(() => /^html?$/i.test(String(props.node.attrs.language || '').trim()))
const htmlRun = ref(0)
const autoHtml = ref(false)
const htmlSourceRequested = ref(false)
const wantsHtml = computed(() => autoHtml.value && isHtml.value && !htmlSourceRequested.value && !!props.node.attrs.code?.trim())
const showSource = computed(() => !wantsHtml.value && !htmlRun.value && (!isMermaid.value || mermaidMode.value === 'source'))

function runHtml() {
  if (!isHtml.value || !previewActive.value || disposed || props.editor.isDestroyed || !props.node.attrs.code?.trim()) return
  collapsed.value = false
  htmlSourceRequested.value = false
  htmlRun.value++
}

function showHtmlSource() {
  htmlSourceRequested.value = true
  htmlRun.value = 0
}

// Keep the user's editor open across keystrokes and viewport callbacks. A new
// reading session or an explicit run can opt back into the preview.
watch([() => props.node.attrs.language, () => props.node.attrs.code], showHtmlSource, { flush: 'sync' })
watch([collapsed, previewActive], ([folded, active]) => {
  if (folded || !active) { htmlRun.value = 0; studio.value = null }
  else if (wantsHtml.value) viewport?.refresh()
}, { flush: 'sync' })

const langComp = new Compartment()
let disposed = false
let languageVersion = 0
let syncingCode = false
let copyTimer
let viewport
let readingActive = false
let highlightVersion = 0

const LANGS = ['auto', 'mermaid', 'python', 'java', 'javascript', 'typescript', 'vue', 'html', 'css', 'json', 'yaml', 'xml', 'sql',
  ...TERMINAL_CODE_LANGUAGES.map(({ value }) => value), 'go', 'rust', 'c', 'cpp', 'csharp', 'php', 'ruby', 'kotlin', 'markdown', 'plaintext']
const isAutomatic = computed(() => ['', 'auto'].includes(String(props.node.attrs.language ?? '').trim().toLowerCase()))
const detectedLanguage = computed(() => isAutomatic.value ? detectTerminalCodeLanguage(props.node.attrs.code) : '')
const renderLanguage = computed(() => isAutomatic.value ? detectedLanguage.value : props.node.attrs.language)
const selectedLanguage = computed(() => isAutomatic.value ? 'auto' : terminalCodeLanguage(props.node.attrs.language) || props.node.attrs.language)
function languageLabel(value) {
  if (value === 'html') return 'HTML'
  const language = value === 'auto' ? detectedLanguage.value : value
  const label = TERMINAL_CODE_LANGUAGES.find(option => option.value === language)?.label || language
  if (value !== 'auto') return label
  return label ? `自动识别 · ${label}` : '自动识别'
}
const languageOptions = computed(() => {
  const current = selectedLanguage.value
  const options = LANGS.includes(current) ? LANGS : [current, ...LANGS]
  return options.map(value => ({ value, label: languageLabel(value) }))
})

/**
 * 只读渲染（速查卡这类只读预览）：语言控件从下拉换成静态标签，CodeMirror 关掉编辑。
 * 取编辑器的 options.editable 而不是 isEditable —— node view 是在 EditorView 构造期间创建的，
 * 那一刻 editor.view 还没赋值，isEditable 会返回 undefined。
 * 行号、复制、折叠全部保留：只读场景照样要能看清、能选中复制命令。
 */
const readonly = props.editor?.options?.editable === false

async function prepareReading() {
  if (view.value || disposed || !previewActive.value || !readingActive || !showSource.value || collapsed.value || highlightedLines.value) return
  const version = ++highlightVersion
  const source = codeBlockDocument(props.node.attrs.code)
  const support = await loadCodeBlockLanguage(renderLanguage.value)
  if (disposed || props.editor.isDestroyed || view.value || !previewActive.value || !readingActive || !showSource.value || collapsed.value || version !== highlightVersion) return
  highlightedLines.value = highlightCodeBlockLines(source, support)
}

function changeLang(language) {
  props.updateAttributes({ language: language === 'auto' ? '' : language })
}

async function setMermaidMode(mode) {
  mermaidMode.value = mode
  collapsed.value = false
  if (showSource.value && !collapsed.value) {
    await nextTick()
    if (disposed || !previewActive.value || props.editor.isDestroyed) return
    viewport?.request()
    if (!readonly) initializeSource()
    view.value?.requestMeasure()
    if (!readonly) view.value?.focus()
  }
}

async function copyCode() {
  try {
    await navigator.clipboard.writeText(props.node.attrs.code || '')
    copied.value = true
    clearTimeout(copyTimer)
    copyTimer = setTimeout(() => (copied.value = false), 1500)
  } catch { /* 剪贴板不可用则忽略 */ }
}

async function configureLanguage() {
  if (!view.value) return
  const version = ++languageVersion
  const language = await loadCodeBlockLanguage(renderLanguage.value)
  if (disposed || props.editor.isDestroyed || version !== languageVersion) return
  view.value?.dispatch({ effects: langComp.reconfigure(language || []) })
}

function initializeSource() {
  if (view.value || disposed || !previewActive.value || !host.value || props.editor.isDestroyed || collapsed.value || !showSource.value) return
  const state = EditorState.create({
    doc: codeBlockDocument(props.node.attrs.code),
    extensions: [
      lineNumbers(),
      history(),
      syntaxHighlighting(defaultHighlightStyle, { fallback: true }),
      bracketMatching(),
      keymap.of([...defaultKeymap, ...historyKeymap, indentWithTab]),
      EditorView.lineWrapping,
      // 只读时连 CodeMirror 一起锁住（否则卡片里的代码块还能改，改完却无处可存）
      EditorState.readOnly.of(readonly),
      EditorView.editable.of(!readonly),
      langComp.of([]),
      EditorView.updateListener.of((u) => {
        if (u.docChanged && !syncingCode && !disposed) props.updateAttributes({ code: u.state.doc.toString() })
      }),
    ],
  })
  view.value = new EditorView({ state, parent: host.value })
  highlightVersion++
  highlightedLines.value = null
  configureLanguage()
  nextTick(() => { if (!disposed && previewActive.value) view.value?.requestMeasure() })
}

async function activateSource(event) {
  // Readonly placeholders allow ordinary browser text selection before mounting.
  if (readonly) return
  event?.preventDefault?.()
  viewport?.request()
  initializeSource()
  await nextTick()
  if (disposed || !previewActive.value || !view.value) return
  const position = event?.clientX != null ? view.value.posAtCoords({ x: event.clientX, y: event.clientY }) : null
  if (position != null) view.value.dispatch({ selection: { anchor: position } })
  view.value.focus()
}

async function activateLanguage(open = false) {
  controlsMounted.value = true
  await nextTick()
  if (disposed || !previewActive.value) return
  languageSelect.value?.focus()
  if (open) languageSelect.value?.toggleMenu?.()
}

onMounted(() => {
  const element = host.value?.closest('.code-block-cm')
  if (disposed || !element || props.editor.isDestroyed) return
  viewport = createCodeBlockViewport({
    editor: props.editor,
    element,
    activate() {
      readingActive = true
      if (wantsHtml.value && !collapsed.value && !htmlRun.value) runHtml()
      else prepareReading()
    },
    onActivity(active, autoPreview = false) {
      previewActive.value = active
      if (autoHtml.value !== autoPreview) {
        autoHtml.value = autoPreview
        htmlSourceRequested.value = false
        htmlRun.value = 0
      }
      if (active) prepareReading()
    },
  })
  // Only the selected, visible source editor may take focus after insertion.
  let pos = null
  try { pos = props.getPos() } catch { return }
  if (!readonly && showSource.value && props.selected && props.editor.view.hasFocus() && props.editor.state.selection.from === pos) {
    viewport.request()
    initializeSource()
    nextTick(() => { if (!disposed && previewActive.value) view.value?.focus() })
  }
})

watch(() => props.node.attrs.language, () => { mermaidMode.value = 'preview' })
watch(renderLanguage, () => {
  highlightVersion++
  highlightedLines.value = null
  prepareReading()
  configureLanguage()
})

watch(() => props.node.attrs.code, code => {
  highlightVersion++
  highlightedLines.value = null
  if (disposed) return
  if (!view.value) { prepareReading(); return }
  const changes = codeBlockChange(view.value.state.doc.toString(), codeBlockDocument(code))
  if (!changes) return
  syncingCode = true
  try { view.value.dispatch({ changes, annotations: Transaction.addToHistory.of(false) }) }
  finally { syncingCode = false }
}, { flush: 'sync' })

watch([collapsed, showSource], async () => {
  if (collapsed.value || !showSource.value) return
  await nextTick()
  if (!disposed) { viewport?.refresh(); prepareReading(); view.value?.requestMeasure() }
})

onBeforeUnmount(() => { disposed = true; viewport?.dispose(); languageVersion++; highlightVersion++; clearTimeout(copyTimer); view.value?.destroy(); view.value = null })
</script>

<template>
  <NodeViewWrapper class="code-block-cm" :class="{ 'is-selected': selected, 'is-diagram': isMermaid, 'is-html': isHtml }" :data-line="node.attrs.dataLine || null">
    <div class="cm-head" contenteditable="false" @mousedown.stop @click.stop @keydown.stop>
      <template v-if="isMermaid">
        <div class="diagram-heading"><el-icon class="diagram-heading-icon"><Share /></el-icon><span>{{ diagramTitle }}</span><span v-if="diagramTitle !== 'Mermaid 图表'" class="diagram-format">Mermaid</span></div>
        <div class="diagram-modes" role="group" :aria-label="diagramTitle + '显示模式'">
          <el-button class="diagram-mode" :class="{ 'is-active': mermaidMode === 'preview' }" :icon="View" :aria-pressed="mermaidMode === 'preview'" @click="setMermaidMode('preview')">预览</el-button>
          <el-button class="diagram-mode" :class="{ 'is-active': mermaidMode === 'source' }" :icon="Edit" :aria-pressed="mermaidMode === 'source'" @click="setMermaidMode('source')">源码</el-button>
        </div>
        <div class="diagram-actions">
          <el-button v-if="diagram && !readonly" class="diagram-action diagram-edit" text :icon="Edit" @click="openDiagram(true)">编辑图表</el-button>
          <el-button class="diagram-action diagram-enlarge" text :icon="FullScreen" title="查看大图" :aria-label="'查看' + diagramTitle + '大图'" :disabled="collapsed || showSource" @click="openDiagram(false)"><span>查看大图</span></el-button>
          <el-button class="diagram-action" text :icon="copied ? Check : DocumentCopy" :title="copied ? '已复制' : '复制源码'" :aria-label="(copied ? '已复制' : '复制') + diagramTitle + '源码'" @click="copyCode" />
          <el-button class="diagram-action" text :icon="collapsed ? ArrowDown : ArrowUp" :title="collapsed ? '展开' : '折叠'" :aria-label="(collapsed ? '展开' : '折叠') + diagramTitle" :aria-expanded="!collapsed" @click="collapsed = !collapsed" />
          <span class="sr-only" role="status">{{ copied ? diagramTitle + '源码已复制' : '' }}</span>
        </div>
      </template>
      <template v-else>
      <el-select v-if="!readonly && controlsMounted" ref="languageSelect" class="cm-lang" size="small" :model-value="selectedLanguage"
        :class="{ 'cm-lang-detected': detectedLanguage }"
        aria-label="代码语言" filterable @change="changeLang" @visible-change="open => { if (open) languageOptionsMounted = true }">
        <template v-if="languageOptionsMounted"><el-option v-for="language in languageOptions" :key="language.value" :label="language.label" :value="language.value" /></template>
      </el-select>
      <button v-else-if="!readonly" type="button" class="cm-lang cm-lang-trigger" aria-label="代码语言" aria-haspopup="listbox"
        :class="{ 'cm-lang-detected': detectedLanguage }"
        @mousedown.prevent="activateLanguage(true)" @focus="activateLanguage()" @keydown.enter.prevent="activateLanguage(true)" @keydown.space.prevent="activateLanguage(true)">
        <span>{{ languageLabel(selectedLanguage) }}</span><span aria-hidden="true">⌄</span>
      </button>
      <!-- 只读时语言是静态标签：没有语言就不显示（跟下拉没选中时的空白一致） -->
      <span v-else-if="node.attrs.language || detectedLanguage" class="cm-lang-text">{{ languageLabel(selectedLanguage) }}</span>
      <span class="cm-head-spacer" />
      <template v-if="isHtml">
        <el-button v-if="htmlRun" class="cm-btn" text size="small" :icon="RefreshRight" title="重新运行" aria-label="重新运行" @click="runHtml" />
        <el-button class="cm-btn html-run" text size="small" :icon="htmlRun ? Edit : VideoPlay" :disabled="!node.attrs.code?.trim()"
                   :title="htmlRun ? '停止演示并返回源码' : '仅运行你信任的 HTML 代码'" @click="htmlRun ? showHtmlSource() : runHtml()">
          {{ htmlRun ? '返回源码' : '运行预览' }}
        </el-button>
      </template>
      <el-button class="cm-btn" text size="small" @click="copyCode">{{ copied ? '已复制' : '复制代码' }}</el-button>
      <el-button class="cm-btn" text size="small" :aria-expanded="!collapsed" @click="collapsed = !collapsed">{{ collapsed ? '展开' : '折叠' }}</el-button>
      </template>
    </div>
    <HtmlDemoPreview v-if="htmlRun && isHtml && previewActive && !collapsed" :key="htmlRun" :source="node.attrs.code" />
    <NoteDiagramPreview v-if="isMermaid" ref="diagramPreview" :model="diagram" :source="node.attrs.code || ''"
                        :active="previewActive && !collapsed && !showSource" :studio="studio" :commit="commitDiagram"
                        @edit="openDiagram(!readonly, $event)" @close="studio = null" />
    <div v-if="isMermaid" v-show="!collapsed && showSource" class="diagram-source-meta" contenteditable="false">
      <span>{{ readonly ? '查看源码' : '编辑源码后，切换预览查看效果' }}</span>
      <el-select v-if="!readonly && controlsMounted" ref="languageSelect" class="cm-lang" size="small" :model-value="selectedLanguage" aria-label="代码语言" filterable @change="changeLang" @visible-change="open => { if (open) languageOptionsMounted = true }">
        <template v-if="languageOptionsMounted"><el-option v-for="language in languageOptions" :key="language.value" :label="language.label" :value="language.value" /></template>
      </el-select>
      <button v-else-if="!readonly" type="button" class="cm-lang cm-lang-trigger" aria-label="代码语言" aria-haspopup="listbox" @mousedown.prevent="activateLanguage(true)" @focus="activateLanguage()" @keydown.enter.prevent="activateLanguage(true)" @keydown.space.prevent="activateLanguage(true)"><span>{{ node.attrs.language || 'plaintext' }}</span><span aria-hidden="true">⌄</span></button>
    </div>
    <div v-show="!collapsed && showSource" ref="host" class="code-block-cm-host">
      <pre v-if="!view" class="cm-source-placeholder" contenteditable="false" :tabindex="readonly ? undefined : 0" :aria-label="readonly ? '代码' : '编辑代码'"
        @mousedown.stop="activateSource" @focus="activateSource"><template v-for="(line, index) in sourceLines" :key="index"><span class="cm-placeholder-number" aria-hidden="true" :data-line-number="index + 1" /><code class="cm-placeholder-line"><template v-if="highlightedLines"><span v-for="(token, tokenIndex) in highlightedLines[index]" :key="tokenIndex" :class="token.className">{{ token.text }}</span></template><template v-else>{{ line }}</template>{{ index < sourceLines.length - 1 ? '\n' : '' }}</code></template></pre>
    </div>
  </NodeViewWrapper>
</template>

<style scoped>
.code-block-cm { border: 1px solid var(--app-border-weak); border-radius: 10px; background: var(--app-card); margin: 1em 0; overflow: hidden; }
.code-block-cm.is-selected { border-color: var(--app-brand); }
.code-block-cm.is-diagram { border-radius: var(--radius-lg, 12px); border-color: var(--app-border); box-shadow: var(--shadow-sm); }
.code-block-cm.is-diagram.is-selected { border-color: var(--app-brand); }
.is-diagram .cm-head { gap: 12px; min-height: 56px; box-sizing: border-box; padding: 10px 16px; background: color-mix(in srgb, var(--app-bg) 50%, var(--app-card)); }
.diagram-heading { display: flex; align-items: center; gap: 8px; color: var(--app-text-1); font: 600 14px/1.5 var(--font-sans, system-ui, sans-serif); white-space: nowrap; }
.diagram-heading-icon { box-sizing: content-box; width: 16px; height: 16px; padding: 8px; border-radius: var(--radius, 8px); background: var(--app-brand-soft); color: var(--app-brand-deep); }
.diagram-format { padding: 2px 6px; border: 1px solid var(--app-border); border-radius: 4px; font: 11px/1.4 ui-monospace, monospace; color: var(--app-text-2); }
.diagram-modes { display: flex; margin-left: auto; gap: 2px; padding: 3px; border: 1px solid var(--app-border); border-radius: var(--radius, 8px); background: var(--app-card); }
.diagram-mode.el-button { margin: 0; height: 28px; padding: 0 10px; border: 0; border-radius: 5px; background: transparent; color: var(--app-text-2); font-size: 12px; }
.diagram-mode.el-button.is-active { background: var(--app-brand-soft); color: var(--app-brand-deep); font-weight: 600; }
.diagram-actions { display: flex; align-items: center; gap: 4px; }
.diagram-action.el-button { height: 32px; min-width: 32px; padding: 8px; margin: 0; color: var(--app-text-2); font-size: 14px; }
.diagram-edit.el-button { font-size: 13px; color: var(--app-brand-deep); background: var(--app-brand-soft); }
.diagram-enlarge.el-button { font-size: 12px; }
.diagram-action.el-button:not(:disabled):hover { background: var(--app-brand-soft); color: var(--app-brand-deep); }
.diagram-mode.el-button:focus-visible, .diagram-action.el-button:focus-visible { outline: 2px solid var(--app-brand); outline-offset: 2px; }
.diagram-source-meta { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 8px 16px; border-bottom: 1px solid var(--app-border-weak); background: var(--app-code-bg); color: var(--app-text-2); font: 12px/1.5 var(--font-sans, system-ui, sans-serif); }
.sr-only { position: absolute; width: 1px; height: 1px; padding: 0; margin: -1px; overflow: hidden; clip: rect(0, 0, 0, 0); white-space: nowrap; border: 0; }
@media (max-width: 600px) {
  .is-diagram .cm-head { gap: 8px; padding: 10px; }
  .diagram-format { display: none; }
  .diagram-modes { margin-left: auto; }
  .diagram-actions { margin-left: auto; }
  .diagram-source-meta { padding: 8px 10px; }
}
@media (max-width: 360px) {
  .diagram-heading-icon { display: none; }
  .diagram-mode.el-button { padding: 0 8px; }
}
.cm-head { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 8px; padding: 4px 10px; border-bottom: 1px solid var(--app-border-weak); }
.cm-lang { width: 126px; min-width: 0; font: 12px/1 ui-monospace, SFMono-Regular, Consolas, monospace; }
.cm-lang :deep(.el-select__wrapper) { min-height: 28px; background: transparent; }
.cm-lang-trigger { height: 28px; display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 0 12px; border: 1px solid var(--app-border); border-radius: var(--el-border-radius-base, 4px); background: transparent; color: var(--app-text-2); cursor: pointer; }
.cm-lang-trigger span:first-child { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.cm-lang-trigger:focus-visible { outline: 2px solid var(--app-brand); outline-offset: -2px; }
/* 只读态的语言标签：去掉下拉的边框与光标感，其余与下拉的字体/颜色一致 */
.cm-lang-text { font: 12px/1 ui-monospace, SFMono-Regular, Consolas, monospace; color: var(--app-text-2); padding: 2px 2px; user-select: none; }
.cm-head-spacer { flex: 1; }
.cm-btn.el-button { height: 28px; margin-left: 0; font-size: 12px; color: var(--app-text-2); padding: 2px 8px; }
.cm-btn.html-run:not(:disabled) { color: var(--app-brand); font-weight: 600; }
.is-html .code-block-cm-host { max-height: min(56vh, 520px); overflow: auto; }
.is-html .cm-lang { width: 92px; }
.cm-btn:hover { background: color-mix(in srgb, var(--app-text-1) 8%, transparent); color: var(--app-text-1); }
.cm-btn:focus-visible { outline: 2px solid var(--app-brand); outline-offset: -2px; }
@media (max-width: 480px) { .cm-head { padding: 6px; gap: 4px; } .cm-lang { width: 106px; } .cm-btn.el-button { padding: 2px 6px; } }
.cm-lang.cm-lang-detected { width: 184px; max-width: 100%; }
/* 行号对齐：不要自定义 line-height，交给 CodeMirror 自带对齐 */
.code-block-cm-host :deep(.cm-editor),
.code-block-cm-host :deep(.cm-editor .cm-scroller),
.code-block-cm-host :deep(.cm-editor .cm-content),
.code-block-cm-host :deep(.cm-editor .cm-gutters) {
  font-family: ui-monospace, SFMono-Regular, Consolas, 'Cascadia Code', monospace;
  font-size: 13.5px;
}
.code-block-cm-host :deep(.cm-gutters) { background: transparent; border: none; color: var(--app-text-3); }
.code-block-cm-host :deep(.cm-editor) { outline: none; }
.cm-source-placeholder { display: grid; grid-template-columns: max-content minmax(0, 1fr); margin: 0; padding: 4px 0; font: 13.5px/1.4 ui-monospace, SFMono-Regular, Consolas, 'Cascadia Code', monospace; tab-size: 4; background: transparent; color: var(--app-text-1); outline: none; }
.cm-placeholder-number { min-width: 20px; padding: 0 3px 0 5px; box-sizing: border-box; text-align: right; color: var(--app-text-3); user-select: none; }
.cm-placeholder-number::before { content: attr(data-line-number); }
.cm-placeholder-line { min-height: 1.4em; padding: 0 2px 0 6px; font: inherit; white-space: break-spaces; word-break: break-word; overflow-wrap: anywhere; }
.cm-placeholder-line .tok-keyword, .cm-placeholder-line .tok-operator { color: #708; }
.cm-placeholder-line .tok-atom, .cm-placeholder-line .tok-bool, .cm-placeholder-line .tok-number { color: #164; }
.cm-placeholder-line .tok-string, .cm-placeholder-line .tok-regexp { color: #a11; }
.cm-placeholder-line .tok-comment { color: #666; }
.cm-placeholder-line .tok-typeName, .cm-placeholder-line .tok-className { color: #085; }
.cm-placeholder-line .tok-variableName.tok-definition, .cm-placeholder-line .tok-propertyName { color: #00f; }
.cm-placeholder-line .tok-meta { color: #555; }
.cm-placeholder-line .tok-link { text-decoration: underline; }
.cm-placeholder-line .tok-invalid { color: #f00; }
:global(html.dark .code-block-cm .cm-placeholder-line .tok-keyword), :global(html.dark .code-block-cm .cm-placeholder-line .tok-operator) { color: #c792ea; }
:global(html.dark .code-block-cm .cm-placeholder-line .tok-atom), :global(html.dark .code-block-cm .cm-placeholder-line .tok-bool), :global(html.dark .code-block-cm .cm-placeholder-line .tok-number) { color: #f78c6c; }
:global(html.dark .code-block-cm .cm-placeholder-line .tok-string), :global(html.dark .code-block-cm .cm-placeholder-line .tok-regexp) { color: #c3e88d; }
:global(html.dark .code-block-cm .cm-placeholder-line .tok-comment), :global(html.dark .code-block-cm .cm-placeholder-line .tok-meta) { color: #8997a7; }
:global(html.dark .code-block-cm .cm-placeholder-line .tok-typeName), :global(html.dark .code-block-cm .cm-placeholder-line .tok-className) { color: #ffcb6b; }
:global(html.dark .code-block-cm .cm-placeholder-line .tok-variableName.tok-definition), :global(html.dark .code-block-cm .cm-placeholder-line .tok-propertyName) { color: #82aaff; }
.cm-source-placeholder:focus-visible { box-shadow: inset 0 0 0 1px var(--app-brand); }
</style>
