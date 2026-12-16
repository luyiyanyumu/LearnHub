import { computed, onScopeDispose, proxyRefs, ref, shallowRef, watch } from 'vue'
import { buildMarkdownOutline } from '../utils/markdownOutline.js'
import { readerPageMarkers } from './readerMarkdownSections.js'

// Only bridge the two views through physical page/chapter markers, never printed
// page numbers, heading text or the ordinal of a virtualized Markdown section.
function sourceSections(artifact, sections, kind) {
  const result = new Map()
  if (!artifact?.markdown || !['pdf', 'epub'].includes(kind) || !/^[a-f\d]{64}$/i.test(artifact.sourceSha256)) return result
  const markers = new Set(readerPageMarkers(artifact.markdown)
    .filter(marker => !!marker[2] === (kind === 'epub')).map(marker => Number(marker[1])))
  const units = kind === 'pdf' ? ['pt', 'px'] : ['chapter']
  const groups = sections.length ? sections : [artifact]
  groups.forEach((group, index) => {
    for (const item of group.pages || []) {
      const page = Number(item.page)
      if (markers.has(page) && units.includes(item.coordinateUnit)
          && (!artifact.report?.totalPages || page <= artifact.report.totalPages)) result.set(page, index)
    }
  })
  return result
}

export function useReaderOutline({ file, tab, kind, pdf, original, markdown, sections, loading, loadMarkdown, readPdf }) {
  const open = ref(false)
  const progress = shallowRef(null)
  const message = ref('')
  const originalTitles = shallowRef([])
  const markdownTitles = shallowRef(null)
  const pdfIndex = shallowRef(null)
  const preferred = ref({})
  const isText = computed(() => tab.value === 'text')
  const source = computed(() => kind.value === 'pdf' ? pdf.value : original.value)
  const available = computed(() => isText.value
    ? !!markdown.value?.markdown && markdown.value.format === 'markdown' && !loading.value
    : tab.value === 'doc' && source.value?.outlineReady && !source.value.hasOutline)
  const visible = computed(() => open.value && available.value)
  const pageSections = computed(() => sourceSections(markdown.value, sections.value, kind.value))
  let controller

  const sources = computed(() => {
    const index = kind.value === 'pdf' && !pdf.value?.outlineReady ? pdfIndex.value : source.value
    const titles = kind.value === 'pdf' ? index?.generatedOutline : originalTitles.value
    const bookmarks = index?.bookmarks
    const options = []
    function add(id, label, items) {
      if (!items?.length) return
      let entries = items
      if (isText.value && id !== 'markdown') {
        entries = items.filter(item => pageSections.value.has(item.page))
          .map(item => ({ ...item, section: pageSections.value.get(item.page) }))
      } else if (!isText.value && id === 'markdown') {
        if (kind.value !== 'pdf') return
        entries = items.filter(item => pageSections.value.has(item.page) && item.page <= pdf.value?.totalPages)
      }
      if (entries.length) options.push({ id, label, entries })
    }
    if (isText.value) add('markdown', 'MD 标题', markdownTitles.value)
    add('native', kind.value === 'epub' ? '原文章节' : '原文书签', bookmarks)
    add('original', '原文标题', titles)
    if (!isText.value) add('markdown', 'MD 标题', markdownTitles.value)
    return options
  })
  const current = computed(() => sources.value.find(s => s.id === preferred.value[tab.value]) || sources.value[0])
  const generated = computed(() => isText.value ? !!markdownTitles.value?.length
    : sources.value.some(source => source.id === 'original'))
  const canReadPdf = computed(() => isText.value && kind.value === 'pdf' && !current.value && pageSections.value.size > 0)
  const emptyMessage = computed(() => {
    if (current.value || progress.value) return ''
    if (isText.value) return canReadPdf.value
      ? '这版 MD 没有可定位的章节标题，可从 PDF 书签或文字层生成。'
      : '这版 MD 没有可定位的章节标题。可使用正文搜索。'
    if (kind.value === 'pdf') return '未找到可靠的章节标题。扫描件可先在「数据清洗」提取文字，再生成目录。'
    return '未找到章节标题。可使用上方的原文搜索。'
  })

  function select(id) {
    preferred.value[tab.value] = id
    message.value = ''
  }

  function cancel() {
    if (controller) message.value = '已取消生成目录。'
    controller?.abort()
    controller = null
    progress.value = null
  }

  function buildText(force = false) {
    if (loading.value || !markdown.value?.markdown || markdown.value.format !== 'markdown') return
    if (force || !markdownTitles.value) markdownTitles.value = buildMarkdownOutline(markdown.value, sections.value)
  }

  async function generate(fromPdf = false) {
    if (controller || !available.value) return
    const task = new AbortController()
    controller = task
    message.value = ''
    const onProgress = (done, total) => {
      if (!task.signal.aborted) progress.value = { done, total }
    }
    try {
      if (isText.value && fromPdf && canReadPdf.value) {
        onProgress(0, 0)
        if (pdf.value?.outlineReady) {
          await pdf.value.generateOutline({ signal: task.signal, onProgress })
        } else {
          const result = await readPdf({ signal: task.signal, onProgress })
          if (task.signal.aborted) return
          pdfIndex.value = result
        }
        if (!task.signal.aborted && !current.value) message.value = 'PDF 中也没有找到能对应到这版 MD 的章节。'
        return
      }
      if (isText.value) {
        buildText(true)
        if (markdownTitles.value?.length) select('markdown')
        else if (current.value) message.value = 'MD 中未找到章节标题，已保留原文目录。'
        return
      }
      onProgress(0, 0)
      const items = await source.value.generateOutline({ signal: task.signal, onProgress })
      if (task.signal.aborted) return
      if (items.length) {
        if (kind.value !== 'pdf') originalTitles.value = items
        select('original')
        return
      }
      if (kind.value === 'pdf') {
        // This only reads an existing artifact. It must never schedule a cleaning job.
        onProgress(0, 0)
        const artifact = await loadMarkdown()
        if (task.signal.aborted) return
        if (!artifact) {
          message.value = '原文没有可用标题，读取结构化 MD 失败。请重试。'
          return
        }
        if (artifact === markdown.value) buildText()
        if (sources.value.some(s => s.id === 'markdown')) {
          select('markdown')
          message.value = '原文没有可用标题，已按结构化 MD 的页码生成。'
          return
        }
      }
      if (current.value) message.value = '未找到新的章节标题，已保留现有目录。'
    } catch {
      if (!task.signal.aborted) message.value = '生成目录失败，请重试。'
    } finally {
      if (task === controller) {
        progress.value = null
        controller = null
      }
    }
  }

  function toggle() {
    open.value = !open.value
    if (!open.value) cancel()
    else if (!isText.value && !current.value) void generate()
  }

  watch(file, () => {
    cancel()
    open.value = false
    preferred.value = {}
    originalTitles.value = []
    pdfIndex.value = null
    markdownTitles.value = null
    message.value = ''
  }, { flush: 'sync' })
  watch(markdown, () => {
    if (isText.value) cancel()
    markdownTitles.value = null
    delete preferred.value.text
    message.value = ''
  }, { flush: 'sync' })
  watch(tab, () => {
    cancel()
    message.value = ''
  }, { flush: 'sync' })
  watch([visible, isText, markdown], () => {
    if (visible.value && isText.value && !markdownTitles.value) void generate()
  })
  onScopeDispose(cancel)
  return proxyRefs({ available, visible, sources, current, progress, generated, message, emptyMessage, canReadPdf,
    toggle, generate, select, cancel })
}
