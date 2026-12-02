import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { compileScript, parse } from '@vue/compiler-sfc'
import * as vue from 'vue'
import * as explorer from '../utils/folderExplorer.js'
import * as folders from '../utils/folders.js'
import * as kinds from '../utils/documentKind.js'
import * as routeReader from '../utils/sourceRouteReader.js'
import * as extractionView from '../utils/documentExtraction.js'
import * as sourceLocation from '../utils/sourceLocation.js'
import * as extractedMarkdown from '../utils/extractedMarkdown.js'
import * as extractionTasks from '../utils/extractionTasks.js'
import * as readerMarkdownSections from './readerMarkdownSections.js'
import * as readerMarkdownProgress from './readerMarkdownProgress.js'

const source = readFileSync(new URL('./FileLibrary.vue', import.meta.url), 'utf8')
const compiled = compileScript(parse(source).descriptor, { id: 'file-explorer-behavior' }).content
const imports = /^import\s+([\s\S]*?)\s+from\s+['"]([^'"]+)['"]\s*;?\r?$/gm
const factory = new Function('modules', compiled
  .replace(imports, (_, names, from) => `const ${names.trim().replace(/\bas\b/g, ':')} = modules[${JSON.stringify(from)}]`)
  .replace('export default', 'return'))
const renderer = vue.createRenderer({
  createElement: tag => ({ tag, children: [] }), createText: text => ({ text }), createComment: text => ({ text }),
  insert: (node, parent) => parent.children.push(node), remove() {}, setText() {}, setElementText() {}, patchProp() {}, parentNode: () => null, nextSibling: () => null,
})
async function flush() { for (let index = 0; index < 25; index++) { await Promise.resolve(); await vue.nextTick() } }
function deferred() { let resolve; const promise = new Promise(done => { resolve = done }); return { promise, resolve } }

async function harness(initialQuery = {}, options = {}) {
  const previousWindow = Object.getOwnPropertyDescriptor(globalThis, 'window')
  Object.defineProperty(globalThis, 'window', { configurable: true, value: Object.assign(new EventTarget(), { location: { search: '' } }) })
  const route = vue.reactive({ path: '/files', query: { ...initialQuery }, hash: '' })
  const pageCalls = [], writes = [], navigation = []
  let directory = [
    { id: 1, name: '研究', parentId: null, itemCount: 4 },
    { id: 7, name: '论文', parentId: 1, itemCount: 2 },
    { id: 8, name: '练习', parentId: null, itemCount: 1 },
  ]
  let result = { list: [{ id: 1, originName: '示例.md', ext: 'md' }], total: 41 }
  let pageLoader = null
  let extractionStartLoader = null
  let extractionLoader = null
  let markdownLoader = null
  let layoutLoader = null
  let mediaLoader = options.mediaLoader || null
  let migrationLoader = options.migrationLoader || null
  const extractionCalls = []
  const markdownCalls = []
  const markdownVersionCalls = [], prompts = [], layoutCalls = []
  const downloadCalls = []
  const mediaJobCalls = [], migrationJobCalls = [], structureJobCalls = [], extractionJobCalls = []
  const recognitionJobCalls = [], recognitionResultCalls = [], cropReads = []
  const messages = []
  let uploadWait = null
  const modules = {
    vue,
    'vue-router': { useRoute: () => route, useRouter: () => ({ async replace(target) { navigation.push(target); route.query = target.query; route.hash = target.hash } }) },
    'element-plus': { ElMessage: { success() {}, error(message) { messages.push(message) } }, ElMessageBox: { confirm: async (...args) => { prompts.push(args); return options.confirm?.(...args) }, prompt: async () => ({ value: '合成示例' }) } },
    '../utils/folderExplorer': explorer, '../utils/folders': folders, '../utils/documentKind': kinds, '../utils/sourceRouteReader': routeReader,
    '../utils/documentExtraction.js': extractionView, '../utils/sourceLocation.js': sourceLocation,
    '../utils/extractedMarkdown.js': extractedMarkdown, '../utils/extractionTasks.js': extractionTasks,
    './readerMarkdownSections.js': readerMarkdownSections,
    './readerMarkdownProgress.js': readerMarkdownProgress,
    '../api': {
      saveBlob(blob, name) { downloadCalls.push({ blob, name }) }, categoryApi: { tree: async () => [] }, folderApi: { list: async () => directory },
      fileApi: {
        rawUrl: id => `/api/files/${id}/raw`,
        extractionPageImageUrl: (id, page, revision) => `/api/files/${id}/extraction-page-image?page=${page}&sourceRevision=${revision}`,
        extractionBlockImageUrl: (id, params) => `/api/files/${id}/extraction-block-image?${new URLSearchParams(params)}`,
        async extractionBlockCrop(id, scope, signal) { cropReads.push({ id, scope, signal }); return options.extractionBlockCrop?.(id, scope, signal) },
        async saveExtractionBlockCrop(id, data) { writes.push({ action: 'saveExtractionBlockCrop', id, data }); return options.saveExtractionBlockCrop?.(id, data) },
        async page(params) { pageCalls.push({ ...params }); return pageLoader ? pageLoader(params) : result },
        async upload(file, categoryId, folderId) { writes.push({ action: 'upload', file, categoryId, folderId }); if (uploadWait) { const wait = uploadWait; uploadWait = null; await wait.promise } },
        async text(id) { writes.push({ action: 'text', id }); return { text: '合成正文', textStatus: 'ok' } },
        async translateCaps() { return {} },
        async extraction(id) { extractionCalls.push(id); return extractionLoader ? extractionLoader(id) : { status: 'not_processed', pages: [], report: null } },
        async extractionCaps() { return { configured: false, available: false, message: '合成环境未启用 OCR', structure: options.structureCapability, multimodal: options.multimodalCapability, deepseekOcr: options.deepSeekOcrCapability, cloudFormulaReview: options.cloudFormulaCapability } },
        async layout(id) { layoutCalls.push(id); return layoutLoader ? layoutLoader(id) : { status: 'ok', pages: [] } },
        async markdown(id, version) { markdownCalls.push(id); markdownVersionCalls.push({ id, version }); return markdownLoader ? markdownLoader(id, version) : { status: 'ok', format: 'markdown', markdown: '# 合成保存正文', indexedMarkdown: '# 合成保存正文', sourceSha256: 'a'.repeat(64), assets: [] } },
        async downloadMarkdown(id, bundle, selection) { writes.push({ action: 'downloadMarkdown', id, bundle, selection }); return options.downloadMarkdown ? options.downloadMarkdown(id, bundle, selection) : { data: new Blob(['synthetic markdown']) } },
        async publishScan(id, data) { writes.push({ action: 'publishScan', id, data }); return options.publishScan?.(id, data) },
        async retainPublishedFormula(id, data) { writes.push({ action: 'retainPublishedFormula', id, data }); return options.retainPublishedFormula?.(id, data) },
        async resolvePublishedFormula(id, data) { writes.push({ action: 'resolvePublishedFormula', id, data }); return options.resolvePublishedFormula?.(id, data) },
        async recognizePublishedFormula(id, data) { writes.push({ action: 'recognizePublishedFormula', id, data }); return options.recognizePublishedFormula?.(id, data) },
        async processMedia(id, force) { writes.push({ action: 'processMedia', id, force }); return { id: 'media-job-1', status: 'queued' } },
        async mediaJob(id) { mediaJobCalls.push(id); return mediaLoader ? mediaLoader(id) : { id, status: 'partial', done: 1, total: 1, failed: 0 } },
        async processStructure(id, { resume }) { writes.push({ action: 'processStructure', id, resume }); return { id: 'structure-job-1', status: 'queued' } },
        async structureJob(id) { structureJobCalls.push(id); return options.structureLoader ? options.structureLoader(id) : { id, status: 'completed' } },
        async reviewExtractionBlock(id, data) { writes.push({ action: 'reviewExtractionBlock', id, data }); return options.reviewExtractionBlock?.(id, data) },
        async recognizeExtractionBlock(id, data) { writes.push({ action: 'recognizeExtractionBlock', id, data }); return options.recognizeExtractionBlock?.(id, data) },
        async startBlockRecognitionJob(id, data) { writes.push({ action: 'startBlockRecognitionJob', id, data }); return options.startBlockRecognitionJob?.(id, data) },
        async startCloudFormulaReviewJob(id, data) { writes.push({ action: 'startCloudFormulaReviewJob', id, data }); return options.startCloudFormulaReviewJob?.(id, data) },
        async blockRecognitionJob(id, params) { recognitionJobCalls.push({ id, params }); return options.blockRecognitionJob?.(id, params) ?? null },
        async stopBlockRecognitionJob(id, data) { writes.push({ action: 'stopBlockRecognitionJob', id, data }); return options.stopBlockRecognitionJob?.(id, data) },
        async blockRecognitionResults(id, data) {
          recognitionResultCalls.push({ id, data })
          return options.blockRecognitionResults?.(id, data) ?? []
        },
        async migrateMarkdown() { writes.push({ action: 'migrateMarkdown' }); return { id: 'migration-job-1', status: 'queued' } },
        async markdownMigration(id) { migrationJobCalls.push(id); return migrationLoader ? migrationLoader(id) : { id, status: 'completed', done: 1, total: 1, failed: 0 } },
        async remove(id) { writes.push({ action: 'remove', id }) },
        async rename(id) { writes.push({ action: 'rename', id }) },
        async updateSummary(id) { writes.push({ action: 'summary', id }) },
        async updateCategory(id) { writes.push({ action: 'category', id }) },
        async startExtraction(id, { resume, method, force }) {
          writes.push({ action: 'startExtraction', id, resume, ...(method && { method }), ...(force && { force }) })
          return extractionStartLoader ? extractionStartLoader(id) : { id: 'extraction-job-1', status: 'queued' }
        },
        async extractionJob(id) { extractionJobCalls.push(id); return options.extractionJobLoader ? options.extractionJobLoader(id) : { id, status: 'completed' } },
        async activeCleaningJobs() { return options.activeCleaningJobs ? options.activeCleaningJobs() : [] },
        async pauseExtractionJob(id, kind) { writes.push({ action: 'pauseExtractionJob', id, kind }); return options.pauseExtractionJob?.(id, kind) },
        async resumeExtractionJob(id, kind) { writes.push({ action: 'resumeExtractionJob', id, kind }); return options.resumeExtractionJob?.(id, kind) },
        async download(id) { writes.push({ action: 'download', id }); return { data: null } },
        async detail(id) { return { id, ext: 'md', originName: '路由示例.md' } },
      },
    },
  }
  for (const match of compiled.matchAll(imports)) if (match[2].endsWith('.vue')) modules[match[2]] = {}
  const component = factory(modules)
  component.render = () => null
  const app = renderer.createApp(component)
  app.mount({ children: [] })
  await flush()
  const state = app._instance.setupState
  return {
    state, route, pageCalls, writes, navigation, extractionCalls, markdownCalls, markdownVersionCalls, prompts, layoutCalls, downloadCalls, mediaJobCalls, migrationJobCalls, structureJobCalls, extractionJobCalls, messages,
    recognitionJobCalls, recognitionResultCalls, cropReads,
    setFolders(next) { directory = next }, setResult(next) { result = next },
    setPageLoader(loader) { pageLoader = loader },
    setExtractionStartLoader(loader) { extractionStartLoader = loader },
    setExtractionLoader(loader) { extractionLoader = loader },
    setMarkdownLoader(loader) { markdownLoader = loader },
    setLayoutLoader(loader) { layoutLoader = loader },
    setMediaLoader(loader) { mediaLoader = loader },
    setMigrationLoader(loader) { migrationLoader = loader },
    holdUpload() { uploadWait = deferred(); return uploadWait },
    async close() { app.unmount(); await flush(); if (previousWindow) Object.defineProperty(globalThis, 'window', previousWindow); else delete globalThis.window },
  }
}

test('file explorer defaults to root, keeps folders above the file page and separates colliding IDs', async () => {
  const h = await harness()
  try {
    assert.equal(h.state.selectedFolder, 0)
    assert.equal(h.pageCalls.at(-1).folderId, 0)
    assert.deepEqual(h.state.explorerRows.map(row => row.__explorerKey), ['folder:1', 'folder:8', 'file:1'])
    assert.equal(h.state.pager.total, 41)
    assert.equal(h.state.visibleFolderCount, 2)
    assert.equal(h.state.selectableFile(h.state.explorerRows[0]), false)
    assert.equal(h.state.selectableFile(h.state.explorerRows[2]), true)
    h.state.onPageChange(2)
    await flush()
    assert.equal(h.pageCalls.at(-1).page, 2)
    assert.equal(h.state.pager.total, 41)
    assert.equal(h.state.explorerRows.filter(explorer.isExplorerFolder).length, 2)
  } finally { await h.close() }
})

test('folder navigation preserves unrelated route options, supports aggregate view and recovers deleted folders', async () => {
  const h = await harness({ folderId: '1', read: '19', data: 'demo' })
  try {
    h.state.openExplorerRow(h.state.explorerRows[0])
    await flush()
    assert.equal(h.state.selectedFolder, 7)
    assert.deepEqual(h.route.query, { folderId: '7', read: '19', data: 'demo' })
    assert.equal(h.pageCalls.at(-1).folderId, 7)
    h.route.query = { ...h.route.query, view: 'all' }
    await flush()
    assert.equal(h.state.selectedFolder, null)
    assert.equal(h.state.explorerRows.some(explorer.isExplorerFolder), false)
    assert.equal('folderId' in h.pageCalls.at(-1), false)
    h.state.selectedFolder = 7
    await flush()
    h.setFolders([{ id: 1, name: '研究', parentId: null }])
    await h.state.refreshCollection()
    await flush()
    assert.equal(h.state.selectedFolder, 0)
    assert.deepEqual(h.route.query, { read: '19', data: 'demo' })
    assert.equal(h.pageCalls.at(-1).folderId, 0)
  } finally { await h.close() }
})

test('folder rows cannot enter any file mutation, reader or bulk move', async () => {
  const h = await harness()
  try {
    const folder = h.state.explorerRows[0], file = h.state.explorerRows.at(-1)
    h.state.onSelectionChange([folder, file])
    assert.deepEqual(h.state.selectedRows.map(row => row.__explorerKey), ['file:1'])
    h.state.openMove([folder, file])
    assert.deepEqual(h.state.moveIds, [1])
    await Promise.all([
      h.state.openReader(folder), h.state.onDownload(folder), h.state.onDelete(folder),
      h.state.onEditSummary(folder), h.state.onRename(folder), h.state.onReextract(folder), h.state.onChangeCategory(folder, 12),
    ])
    assert.deepEqual(h.writes, [])
    assert.equal(h.state.reader, null)
    h.state.openExplorerRow(file, null, { target: { closest: () => ({ classList: { contains: () => false } }) } })
    assert.equal(h.state.reader, null)
    await h.state.openReader(file)
    assert.equal(h.state.reader.id, 1)
    assert.deepEqual(h.writes, [])
  } finally { await h.close() }
})

test('rapid navigation ignores old responses and selection events while a new folder loads', async () => {
  const h = await harness()
  try {
    const oldRow = h.state.explorerRows.at(-1)
    h.state.onSelectionChange([oldRow])
    assert.equal(h.state.selectedRows.length, 1)
    const first = deferred(), latest = deferred()
    h.setPageLoader(params => params.folderId === 7 ? first.promise : latest.promise)
    h.state.selectedFolder = 7
    await flush()
    h.state.onSelectionChange([oldRow])
    assert.equal(h.state.selectedRows.length, 0)
    h.state.selectedFolder = 8
    await flush()
    latest.resolve({ list: [{ id: 82, originName: '最新示例.md' }], total: 5 })
    await flush()
    first.resolve({ list: [{ id: 71, originName: '旧示例.md' }], total: 33 })
    await flush()
    assert.equal(h.state.selectedFolder, 8)
    assert.deepEqual(h.state.list.map(row => row.id), [82])
    assert.equal(h.state.pager.total, 5)
    assert.equal(h.state.loading, false)
    h.state.onSelectionChange([oldRow])
    assert.equal(h.state.selectedRows.length, 0)
  } finally { await h.close() }
})

test('an upload batch retains its original folder while navigation changes the current page', async () => {
  const h = await harness({ folderId: '7' })
  try {
    const wait = h.holdUpload()
    const target = { files: [{ name: '合成甲.md' }, { name: '合成乙.md' }], value: 'selected' }
    const uploading = h.state.onFileChosen({ target })
    await flush()
    h.state.selectedFolder = 8
    await flush()
    h.state.pager.page = 2
    wait.resolve()
    await uploading
    await flush()
    assert.deepEqual(h.writes.map(call => call.folderId), [7, 7])
    assert.equal(h.state.selectedFolder, 8)
    assert.equal(h.state.pager.page, 2)
    assert.equal(h.pageCalls.at(-1).folderId, 8)
    assert.equal(target.value, '')
    assert.equal(h.state.uploading, false)
  } finally { await h.close() }
})

test('正文徽标区分部分完成、完整清洗和覆盖范围未知', async () => {
  const h = await harness()
  try {
    const row = { id: 21, ext: 'pdf', textStatus: 'ok', textChars: 5967 }
    const partial = {
      ...row,
      extractionCoverage: {
        totalPages: 431, processedPages: 431, completedPages: 9, partial: true, truncated: true,
        limitReasons: [{ code: 'batch_time', amount: 120 }],
      },
      textError: '已保留上次正文和定位。',
    }
    assert.equal(h.state.textLabel(partial), '部分完成 9/431 页')
    assert.equal(h.state.textTagType(partial), 'warning')
    assert.equal(h.state.textHint(partial), '已收录 5,967 字。可用 9 / 431 页。本批达到 120 秒时限。已保留上次正文和定位。可继续清洗剩余页。')
    assert.equal(h.state.canContinueExtraction(partial), true)

    const allPages = { totalPages: 9, processedPages: 9, completedPages: 9 }
    for (const flag of ['partial', 'truncated']) {
      const partialContent = { ...row, extractionCoverage: { ...allPages, [flag]: true } }
      assert.equal(h.state.textLabel(partialContent), '部分完成')
      assert.equal(h.state.textTagType(partialContent), 'warning')
    }
    const complete = { ...row, extractionCoverage: { ...allPages, partial: false, truncated: false } }
    assert.equal(h.state.textLabel(complete), '已收录 5,967 字')
    assert.equal(h.state.textTagType(complete), 'success')
    assert.equal(h.state.textLabel(row), '已收录 5,967 字')
    assert.equal(h.state.textTagType(row), 'info')
    assert.match(h.state.textHint(row), /覆盖范围待核对/)
    const unknown = { ...row, extractionCoverage: { ...allPages, completedPages: null, truncated: true } }
    assert.equal(h.state.textLabel(unknown), '部分完成')
    assert.match(h.state.textHint(unknown), /部分内容待核对。请查看清洗报告/)
    assert.doesNotMatch(h.state.textHint(unknown), /可用|上限/)
    assert.equal(h.state.canContinueExtraction(unknown), false)
  } finally { await h.close() }
})

test('extraction guidance distinguishes recoverable PDF size, persistent limits and media', async () => {
  const h = await harness()
  try {
    const row = { id: 21, ext: 'pdf', textStatus: 'ok', textChars: 123, extractionCoverage: {
      totalPages: 262, processedPages: 262, completedPages: 34, partial: true, truncated: true,
      limitReasons: [{ code: 'page_pixels', amount: 12000000 }],
    } }
    assert.equal(h.state.textLabel(row), '部分完成 34/262 页')
    assert.match(h.state.textHint(row), /部分页面超过单页 1,200 万像素上限。可继续清洗，系统会按页尺寸调整渲染/)
    assert.equal(h.state.canContinueExtraction(row), true)
    const image = { ...row, ext: 'png', extractionCoverage: {
      ...row.extractionCoverage, totalPages: 1, processedPages: 1, completedPages: 0,
    } }
    assert.equal(h.state.canContinueExtraction(image), false)
    assert.match(h.state.textHint(image), /可缩小或分割原图后再清洗/)
    const tiff = { ...row, ext: 'tiff' }
    assert.equal(h.state.canContinueExtraction(tiff), true)
    assert.match(h.state.textHint(tiff), /可继续清洗其他页/)

    const capacity = { ...row, extractionCoverage: { ...row.extractionCoverage, limitReasons: [
      { code: 'batch_time', amount: 120 }, { code: 'document_capacity' },
    ] } }
    assert.equal(h.state.canContinueExtraction(capacity), false)
    assert.match(h.state.textHint(capacity), /累计容量上限。可按章节拆分资料后再清洗/)
    await h.state.onReextract(capacity)
    assert.deepEqual(h.writes, [])

    const media = { ...row, extractionCoverage: { ...row.extractionCoverage, completedPages: 262,
      limitReasons: [{ code: 'media_limit' }],
    } }
    assert.equal(h.state.canContinueExtraction(media), false)
    assert.match(h.state.textHint(media), /本批公式与图片处理达到预算。可继续处理公式与图片/)
    await h.state.openReader(media)
    h.setExtractionLoader(() => ({ status: 'ok', completedPages: 34,
      report: { totalPages: 262, processedPages: 262, partial: true },
      limitReasons: [{ code: 'page_pixels', amount: 12000000 }],
    }))
    await h.state.ensureExtraction(true)
    assert.equal(h.state.readerCanContinue, true)
    assert.match(h.state.readerLimitHints[0].text, /1,200 万像素/)
  } finally { await h.close() }
})

test('legacy skipped documents explain how to retry without retaining the obsolete size restriction', async () => {
  const h = await harness()
  try {
    const row = { id: 21, originName: '合成大文件.pdf', textStatus: 'skipped', textError: '文件超过 20MB，未抽取正文' }
    assert.equal(h.state.textLabel(row), '待清洗')
    assert.match(h.state.textHint(row), /此前.*数据清洗/)
    assert.doesNotMatch(h.state.textHint(row), /20MB/)
    h.state.readerStatus = 'skipped'
    h.state.readerError = row.textError
    assert.equal(h.state.statusHint(), h.state.textHint(row))
    const current = { textStatus: 'skipped', textError: '源文件超过 200 MiB 正文抽取上限，原件已保留，可拆分后抽取。' }
    assert.equal(h.state.textLabel(current), '已跳过')
    assert.equal(h.state.textHint(current), current.textError)
    await h.state.onReextract(row)
    assert.deepEqual(h.writes, [{ action: 'startExtraction', id: 21, resume: false }])
  } finally { await h.close() }
})

test('re-extraction ignores duplicate clicks for the same file and remains busy until the list refreshes', async () => {
  const extraction = deferred(), refresh = deferred()
  const h = await harness({}, { extractionJobLoader: () => extraction.promise })
  try {
    const row = { id: 21, textStatus: 'skipped' }
    h.setPageLoader(() => refresh.promise)
    await h.state.onReextract(row)
    assert.equal(h.state.isReextracting(row), true)
    assert.equal(h.state.isReextracting({ id: 21, __folder: true }), false)
    await h.state.onReextract({ ...row, id: '21' })
    assert.deepEqual(h.writes, [{ action: 'startExtraction', id: 21, resume: false }])
    extraction.resolve({ id: 'extraction-job-1', status: 'completed' })
    await flush()
    assert.equal(h.state.isReextracting(row), true)
    refresh.resolve({ list: [{ ...row, textStatus: 'ok', textChars: 123 }], total: 1 })
    await flush()
    assert.equal(h.state.isReextracting(row), false)
    assert.equal(h.state.list[0].textStatus, 'ok')
  } finally { await h.close() }
})

test('starting a failed extraction can be retried once the error is visible', async () => {
  const h = await harness()
  try {
    const first = { id: 21 }
    h.setExtractionStartLoader(() => Promise.reject(new Error('合成抽取失败')))
    await h.state.onReextract(first)
    assert.deepEqual(h.messages, ['合成抽取失败'])
    assert.equal(h.state.isReextracting(first), false)
    h.setExtractionStartLoader(null)
    await h.state.onReextract(first)
    assert.equal(h.writes.filter(call => call.id === 21).length, 2)
    assert.deepEqual(h.extractionJobCalls, ['extraction-job-1'])
  } finally { await h.close() }
})

test('local and cloud jobs track independent files and pause or continue without resubmitting either file', async () => {
  const local = { id: 41, name: '合成本地.pdf', ext: 'pdf' }
  const cloud = { id: 42, name: '合成云端.pdf', ext: 'pdf' }
  const localJob = { id: 'local-job', fileId: local.id, method: 'ocr', status: 'running', pausable: true, canPause: true,
    pageProgress: { stage: 'extracting', completedPages: 4, totalPages: 8, currentPage: 5 } }
  const cloudJob = { ...localJob, id: 'cloud-job', fileId: cloud.id, method: 'deepseek_ocr',
    pageProgress: { stage: 'extracting', completedPages: 1, totalPages: 6, currentPage: 2 } }
  const pauseReceipt = deferred(), checkpoint = deferred()
  let localServerState = localJob
  const h = await harness({}, {
    extractionJobLoader: id => id === 'cloud-job' ? cloudJob : localServerState,
    async pauseExtractionJob(id) {
      if (id === 'cloud-job') throw new Error('合成暂停失败')
      await pauseReceipt.promise
      localServerState = checkpoint.promise
      return { ...localJob, status: 'pausing', canPause: false }
    },
    async resumeExtractionJob(id) {
      assert.equal(id, 'local-job')
      localServerState = { ...localJob, resume: true }
      return localServerState
    },
  })
  try {
    h.setExtractionStartLoader(id => id === local.id ? localJob : cloudJob)
    await Promise.all([h.state.onReextract(local, 'ocr'), h.state.onReextract(cloud, 'deepseek_ocr')])
    await flush()
    assert.equal(h.state.documentJobs.filter(task => task.job.status === 'running').length, 2)
    assert.equal(h.state.textLabel(local), '可用 4 / 8 页')
    assert.equal(h.state.textLabel(cloud), '可用 1 / 6 页')

    const pause = h.state.controlPageJob('extraction', h.state.pageJobs[41])
    await h.state.controlPageJob('extraction', h.state.pageJobs[41])
    assert.equal(h.state.pageJobControls[41], 'local-job')
    assert.equal(h.state.pageJobControls[42], undefined)
    pauseReceipt.resolve()
    await pause
    assert.equal(h.state.pageJobs[41].status, 'pausing')
    assert.equal(h.state.pageJobs[42].status, 'running')
    checkpoint.resolve({ ...localJob, status: 'paused', canPause: false, canResume: true })
    await flush()
    assert.equal(h.state.textLabel(local), '已暂停 · 可用 4 / 8 页')
    assert.equal(h.state.pageJobs[42].status, 'running')
    assert.equal(h.state.canStartExtraction(local), false)
    assert.equal(h.state.isReextractingInBackground(local), false)

    await h.state.controlPageJob('extraction', h.state.pageJobs[42])
    await flush()
    assert.match(h.state.pageJobErrors[42], /未能暂停清洗.*合成暂停失败/)
    assert.equal(h.state.pageJobErrors[41], undefined)
    await h.state.controlPageJob('extraction', h.state.pageJobs[41])
    await flush()
    assert.equal(h.state.pageJobs[41].status, 'running')
    assert.equal(h.state.pageJobs[42].id, 'cloud-job')
    assert.deepEqual(h.writes.map(({ action, id }) => [action, id]), [
      ['startExtraction', 41], ['startExtraction', 42],
      ['pauseExtractionJob', 'local-job'], ['pauseExtractionJob', 'cloud-job'], ['resumeExtractionJob', 'local-job'],
    ])
  } finally { await h.close() }
})

test('read-only server discovery restores both file tasks and selects only the open reader job', async () => {
  const local = { id: 'structured-local', kind: 'structure', fileId: 41, status: 'paused', pausable: true, canResume: true }
  const cloud = { id: 'remote-ocr', kind: 'extraction', fileId: 42, status: 'running', method: 'deepseek_ocr', pausable: true, canPause: true }
  const h = await harness({ read: '42' }, {
    async activeCleaningJobs() { return [local, cloud] },
    async structureLoader() { return local },
    async extractionJobLoader() { return cloud },
    async resumeExtractionJob() { return { ...local, canResume: false, status: 'queued' } },
  })
  try {
    assert.equal(h.state.documentJobs.length, 2)
    assert.equal(h.state.readerPageJob.id, cloud.id)
    assert.deepEqual(h.structureJobCalls, [local.id])
    assert.deepEqual(h.extractionJobCalls, [cloud.id])
    assert.equal(h.writes.length, 0)
    await h.state.controlPageJob('structure', h.state.pageJobs[41])
    assert.deepEqual(h.writes, [{ action: 'resumeExtractionJob', id: local.id, kind: 'structure' }])
    assert.equal(h.state.readerPageJob.id, cloud.id)
  } finally { await h.close() }
})

test('a partial PDF resumes with actual page counts, then refreshes the saved report without clearing its location', async () => {
  let job = { status: 'running', pageProgress: { stage: 'extracting', currentPage: 10, completedPages: 9, totalPages: 431 } }
  const h = await harness({}, { extractionJobLoader: async () => job })
  try {
    const row = { id: 21, ext: 'pdf', textStatus: 'ok', extractionCoverage: { completedPages: 9, processedPages: 431, totalPages: 431, partial: true } }
    assert.equal(h.state.textLabel(row), '部分完成 9/431 页')
    assert.equal(h.state.canContinueExtraction(row), true)
    await h.state.openReader(row)
    h.state.readerLocation = { page: 2 }
    h.state.switchReaderTab('extraction')
    await h.state.onReextract(row)
    await flush()
    assert.deepEqual(h.writes.filter(call => call.action === 'startExtraction'), [{ action: 'startExtraction', id: 21, resume: true }])
    assert.equal(h.state.readerPageProgress.pages, '可用 9 / 431 页')
    assert.equal(h.state.readerPageProgress.percentage, 2)
    assert.match(h.state.readerPageProgress.detail, /原文第 10 页/)
    await h.state.processReaderMedia()
    assert.equal(h.writes.some(call => call.action === 'processMedia'), false)
    h.setExtractionLoader(async () => ({ status: 'ok', completedPages: 17, report: { totalPages: 431, processedPages: 431, partial: true } }))
    job = { status: 'partial', pageProgress: { stage: 'saving', currentPage: 0, completedPages: 17, totalPages: 431 } }
    h.state.resumeDocumentTask('extraction')
    await flush()
    assert.equal(h.state.readerPageProgress.pages, '可用 17 / 431 页')
    assert.equal(h.state.readerExtraction.completedPages, 17)
    assert.equal(h.state.readerLocation.page, 2)
    assert.equal(h.state.canStartExtraction(row), true)
    assert.equal(h.state.canContinueExtraction({ ...row, ext: 'docx' }), false)
  } finally { await h.close() }
})

test('re-extraction requests wait for large document processing instead of the default 15 second timeout', async () => {
  const apiSource = readFileSync(new URL('../api/index.js', import.meta.url), 'utf8')
  const block = apiSource.match(/export const fileApi = (\{[\s\S]*?\n\})\r?\n/)[1]
  const calls = []
  const api = new Function('request', `return (${block})`)({ post(...args) { calls.push(args) } })
  api.reextract(21)
  assert.deepEqual(calls, [['/files/21/reextract', {}, { timeout: 0 }]])
})

test('a staged scan resumes its missing pages while published coverage remains complete', async () => {
  const summary = { completedPages: 20, report: { totalPages: 431, partial: true } }
  const row = { id: 21, ext: 'pdf', textStatus: 'ok', textChars: 123,
    extractionCoverage: { completedPages: 431, totalPages: 431, partial: false }, pendingUpgrade: true, scanProgress: summary }
  const h = await harness({}, { structureCapability: { configured: true, available: true } })
  try {
    let report = { status: 'ok', completedPages: 431, report: { totalPages: 431 }, pendingUpgrade: true, scanProgress: summary }
    h.setExtractionLoader(async () => report)
    await h.state.openReader(row)
    await flush()
    assert.equal(h.state.readerCoverage.completedPages, 431)
    assert.equal(h.state.readerPendingScan.completedPages, 20)
    assert.equal(h.state.readerCanContinue, true)
    assert.equal(h.state.textLabel(row), '清洗待继续 20/431 页')
    assert.equal(h.state.canOpenUnpublishedCleaning(row), false)
    assert.match(h.state.textHint(row), /原有正文可用 431 \/ 431 页/)
    assert.equal(h.state.extractionActionLabel(row), '继续清洗')
    assert.deepEqual(h.writes.filter(call => call.action !== 'text'), [])
    await h.state.onReextract(row)
    await flush()
    assert.deepEqual(h.writes.filter(call => call.action === 'startExtraction'), [{ action: 'startExtraction', id: 21, resume: true }])
    report = { status: 'ok', completedPages: 431, report: { totalPages: 431 }, pipelineVersion: 'document-ingestion-v5-scan-hq2' }
    await h.state.ensureExtraction(true)
    assert.equal(h.state.readerPendingScan, null)
    assert.equal(h.state.readerCanContinue, false)
  } finally { await h.close() }
})

test('a fully covered unpublished scan opens the latest structured Markdown and shows its publication conditions', async () => {
  const report = { totalPages: 2, partial: false }
  const published = { id: 21, ext: 'pdf', textStatus: 'ok', textChars: 123,
    extractionCoverage: { ...report, completedPages: 2 } }
  const staged = { ...published, pendingUpgrade: true, scanProgress: { completedPages: 2, report } }
  const h = await harness()
  try {
    h.setMarkdownLoader(async () => versionedMarkdown('candidate', {
      reviewSummary: { formulaCount: 0, otherCount: 0, total: 0, complete: true },
      retrievalReview: { required: true, canPublish: false, blockers: ['未完整保留原文定位'] },
    }))
    assert.equal(h.state.textLabel(staged), '清洗未发布')
    assert.match(h.state.textHint(staged), /尚未发布.*「结构化 MD」查看发布条件/)
    assert.equal(h.state.canOpenUnpublishedCleaning(staged), true)
    assert.equal(h.state.canOpenUnpublishedCleaning(published), false)
    assert.equal(h.state.textLabel(published), '已收录 123 字')

    h.state.openReaderTab(staged, 'text')
    await flush()
    assert.equal(h.state.readerTab, 'text')
    assert.deepEqual(h.markdownVersionCalls, [{ id: 21, version: 'latest' }])
    assert.equal(h.state.markdownIsCandidate, true)
    assert.equal(h.state.markdownReview.total, 0)
    assert.deepEqual(h.state.retrievalReview.blockers, ['未完整保留原文定位'])
    assert.equal(h.state.canPublishSelectedScan, false)
    assert.deepEqual(h.writes, [])
  } finally { await h.close() }
})

test('document cleaning invokes a configured multimodal model only on explicit start and only for supported files', async () => {
  const h = await harness({}, { multimodalCapability: { available: true, profile: '合成视觉档案', model: 'synthetic-vision' } })
  try {
    await h.state.openReader({ id: 20, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    assert.equal(h.state.readerCleaningMethod, 'ocr')
    h.state.readerCleaningMethod = 'vision'
    assert.equal(h.state.readerCleaningAction, '开始多模态清洗')
    assert.equal(h.state.multimodalLabel, '合成视觉档案 / synthetic-vision')
    assert.equal(h.writes.some(call => call.action === 'startExtraction'), false)
    await h.state.runReaderCleaning()
    await flush()
    assert.deepEqual(h.writes.filter(call => call.action === 'startExtraction'), [
      { action: 'startExtraction', id: 20, resume: false, method: 'vision', force: true },
    ])
    await h.state.openReader({ id: 21, ext: 'docx' })
    assert.equal(h.state.readerCleaningMethod, 'ocr')
    assert.equal(h.state.multimodalAvailable, false)
    h.state.readerCleaningMethod = 'vision'
    await h.state.runReaderCleaning()
    assert.equal(h.writes.filter(call => call.action === 'startExtraction').length, 1)
  } finally { await h.close() }
})

test('a multimodal candidate needs explicit continuation and switching to OCR starts a fresh cleaning run', async () => {
  const pipelineVersion = 'document-ingestion-v6-vision'
  const summary = { pipelineVersion, completedPages: 1, report: { totalPages: 4, partial: true } }
  const row = { id: 22, ext: 'pdf', pendingUpgrade: true, scanProgress: summary }
  const h = await harness({}, { multimodalCapability: { available: true } })
  try {
    h.setExtractionLoader(async () => ({
      status: 'ok', pendingUpgrade: true, scanProgress: summary,
      scanCandidate: { pipelineVersion, pages: [] },
    }))
    await h.state.onReextract(row)
    await flush()
    assert.equal(h.state.readerTab, 'extraction')
    assert.equal(h.state.readerCleaningMethod, 'vision')
    assert.equal(h.state.readerCleaningAction, '继续多模态清洗')
    assert.equal(h.writes.some(call => call.action === 'startExtraction'), false)
    h.state.extractionReportMode = 'candidate'
    assert.equal(h.state.reportCleaningMethod, 'vision')
    await h.state.runReaderCleaning()
    await flush()
    assert.deepEqual(h.writes.filter(call => call.action === 'startExtraction'), [
      { action: 'startExtraction', id: 22, resume: true, method: 'vision' },
    ])
    h.state.readerCleaningMethod = 'ocr'
    assert.equal(h.state.readerCleaningCanResume, false)
    await h.state.runReaderCleaning()
    await flush()
    assert.deepEqual(h.writes.filter(call => call.action === 'startExtraction').at(-1),
      { action: 'startExtraction', id: 22, resume: false, method: 'ocr', force: true })
  } finally { await h.close() }
})

const deepSeekPipeline = 'document-ingestion-v7-deepseek-ocr'

test('a configured compatible gateway uses its provider name and does not depend on multimodal availability', async () => {
  const h = await harness({}, {
    deepSeekOcrCapability: { configured: true, available: true, official: false, providerLabel: '合成兼容 OCR 服务' },
    multimodalCapability: { available: false },
  })
  try {
    await h.state.openReader({ id: 23, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    assert.equal(h.state.readerCleaningMethod, 'ocr')
    assert.equal(h.state.multimodalAvailable, false)
    h.state.readerCleaningMethod = 'deepseek_ocr'
    assert.equal(h.state.deepSeekOcrOfficial, false)
    assert.equal(h.state.deepSeekOcrLabel, '合成兼容 OCR 服务')
    assert.equal(h.state.cleaningSourceLabel('deepseek_ocr'), '合成兼容 OCR 服务')
    assert.equal(h.state.readerCleaningDisabled, false)
    await h.state.runReaderCleaning()
    await flush()
    assert.equal(h.state.documentJobs[0].title, '合成兼容 OCR 服务')
    assert.deepEqual(h.writes.filter(call => call.action === 'startExtraction'), [
      { action: 'startExtraction', id: 23, resume: false, method: 'deepseek_ocr', force: true },
    ])
    assert.match(source, /设置 → 模型 → OCR 模型/)
    assert.match(source, /设置 → 模型 → 大语言模型/)
  } finally { await h.close() }
})

test('DeepSeek official OCR requires explicit start, an enabled account and a supported file', async () => {
  const h = await harness({}, { deepSeekOcrCapability: { available: true } })
  try {
    await h.state.openReader({ id: 23, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    assert.equal(h.state.readerCleaningMethod, 'ocr')
    h.state.readerCleaningMethod = 'deepseek_ocr'
    assert.equal(h.state.readerCleaningAction, '开始云端 OCR')
    assert.equal(h.state.readerCleaningDisabled, false)
    assert.equal(h.writes.some(call => call.action === 'startExtraction'), false)
    await h.state.runReaderCleaning()
    await flush()
    assert.equal(h.state.documentJobs[0].title, 'DeepSeek 官方 OCR')
    assert.deepEqual(h.writes.filter(call => call.action === 'startExtraction'), [
      { action: 'startExtraction', id: 23, resume: false, method: 'deepseek_ocr', force: true },
    ])
    for (const ext of ['docx', 'pptx', 'jfif']) {
      await h.state.openReader({ id: 24, ext })
      assert.equal(h.state.readerCleaningMethod, 'ocr')
      assert.equal(h.state.deepSeekOcrAvailable, true)
    }
    for (const row of [{ id: 24, ext: 'png', size: 100 * 1024 * 1024 + 1 }, { id: 25, ext: 'md' }]) {
      await h.state.openReader(row)
      h.state.readerCleaningMethod = 'deepseek_ocr'
      assert.equal(h.state.readerCleaningDisabled, true)
      await h.state.runReaderCleaning()
    }
    assert.equal(h.writes.filter(call => call.action === 'startExtraction').length, 1)
  } finally { await h.close() }
  const unavailable = await harness({}, { deepSeekOcrCapability: { available: false, reason: '合成密钥未配置' } })
  try {
    await unavailable.state.openReader({ id: 23, ext: 'pdf' })
    unavailable.state.readerCleaningMethod = 'deepseek_ocr'
    assert.equal(unavailable.state.readerCleaningDisabled, true)
    await unavailable.state.runReaderCleaning()
    assert.equal(unavailable.writes.some(call => call.action === 'startExtraction'), false)
  } finally { await unavailable.close() }
})

test('DeepSeek official OCR can start a large PDF that exceeded local processing limits', async () => {
  const h = await harness({}, { deepSeekOcrCapability: { available: true } })
  try {
    const row = { id: 24, ext: '.PDF', size: 240 * 1024 * 1024, textStatus: 'skipped', textError: '文件超过本地正文抽取上限' }
    await h.state.openReader(row)
    h.state.switchReaderTab('extraction')
    await flush()
    assert.equal(h.state.readerCleaningMethod, 'ocr')
    assert.equal(h.state.readerBodyLimited, false)
    h.state.readerCleaningMethod = 'deepseek_ocr'
    assert.equal(h.state.deepSeekOcrFileTooLarge, false)
    assert.equal(h.state.readerCleaningDisabled, false)
    assert.equal(h.writes.some(call => call.action === 'startExtraction'), false)
    await h.state.runReaderCleaning()
    assert.deepEqual(h.writes.filter(call => call.action === 'startExtraction'), [
      { action: 'startExtraction', id: 24, resume: false, method: 'deepseek_ocr', force: true },
    ])
  } finally { await h.close() }
})

test('a DeepSeek PDF candidate stopped by an old capacity limit resumes after user action', async () => {
  const summary = { pipelineVersion: deepSeekPipeline, completedPages: 296, report: { totalPages: 431, partial: true },
    limitReasons: [{ code: 'document_capacity' }], canResumeCharacterLimit: true }
  const row = { id: 24, ext: 'pdf', size: 240 * 1024 * 1024, pendingUpgrade: true, scanProgress: summary }
  const h = await harness({}, { deepSeekOcrCapability: { available: true }, multimodalCapability: { available: true } })
  try {
    h.setExtractionLoader(async () => ({
      status: 'ok', pendingUpgrade: true, scanProgress: summary, pipelineVersion: 'document-ingestion-v5-scan-hq2',
      completedPages: 431, report: { totalPages: 431, processedPages: 431, meanConfidence: .92 },
      scanCandidate: { ...summary, pages: [] },
    }))
    await h.state.onReextract(row)
    await flush()
    assert.equal(h.state.readerTab, 'extraction')
    assert.equal(h.state.readerCleaningMethod, 'deepseek_ocr')
    assert.equal(h.state.readerBodyLimited, false)
    assert.equal(h.state.readerCleaningCanResume, true)
    assert.equal(h.state.readerCleaningAction, '继续云端 OCR')
    assert.equal(h.state.reportCleaningMethod, 'ocr')
    assert.equal(h.state.reportCoverage.completedPages, 431)
    h.state.extractionReportMode = 'candidate'
    assert.equal(h.state.reportCleaningMethod, 'deepseek_ocr')
    assert.equal(h.state.reportCoverage.completedPages, 296)
    assert.match(h.state.reportLimitHints[0].text, /上次清洗/)
    assert.equal(h.state.extractionGuidance(h.state.reader, h.state.reportCoverage), '可继续清洗剩余页。')
    assert.equal(h.writes.some(call => call.action === 'startExtraction'), false)
    await h.state.runReaderCleaning()
    await flush()
    assert.deepEqual(h.writes.filter(call => call.action === 'startExtraction'), [
      { action: 'startExtraction', id: 24, resume: true, method: 'deepseek_ocr' },
    ])
    h.state.readerCleaningMethod = 'vision'
    assert.equal(h.state.readerCleaningCanResume, false)
    await h.state.runReaderCleaning()
    await flush()
    assert.deepEqual(h.writes.filter(call => call.action === 'startExtraction').at(-1),
      { action: 'startExtraction', id: 24, resume: false, method: 'vision', force: true })
    await h.state.openReader({ ...row, id: 25, ext: 'tiff', size: 4096 })
    assert.equal(h.state.readerCleaningMethod, 'deepseek_ocr')
    assert.equal(h.state.readerCleaningCanResume, false)
    assert.equal(h.state.readerCleaningAction, '重新云端 OCR')
  } finally { await h.close() }
})

test('the published cleaning report can restore its supported local or visual method after an old capacity limit', async () => {
  const h = await harness({}, { multimodalCapability: { available: true } })
  try {
    for (const [method, pipelineVersion] of [['ocr', 'document-ingestion-v5-scan-hq2'], ['vision', 'document-ingestion-v6-vision']]) {
      h.setExtractionLoader(async () => ({
        status: 'ok', pipelineVersion, completedPages: 296, report: { totalPages: 431, partial: true },
        limitReasons: [{ code: 'document_capacity' }], canResumeCharacterLimit: true,
      }))
      await h.state.openReader({ id: 26, ext: 'pdf' })
      h.state.switchReaderTab('extraction')
      await flush()
      assert.equal(h.state.readerCleaningMethod, method)
      assert.equal(h.state.readerBodyLimited, false)
      assert.equal(h.state.readerCleaningCanResume, true)
      await h.state.runReaderCleaning()
      await flush()
      assert.deepEqual(h.writes.filter(call => call.action === 'startExtraction').at(-1),
        { action: 'startExtraction', id: 26, resume: true, method })
    }
  } finally { await h.close() }
})

const sourceRevision = 'a'.repeat(64)
function syntheticExtraction(revision = sourceRevision) {
  return { status: 'ok', sourceSha256: revision, report: { totalPages: 2, processedPages: 2, ocrPages: 1, rejectedPages: 1, partial: true },
    pages: [{ page: 2, width: 800, height: 600, coordinateUnit: 'pt', method: 'ocr', blocks: [
      { id: 'accepted-1', page: 2, rect: [80, 60, 240, 120], cleanText: '合成检索正文', rawText: '合成 检索正文', confidence: .96, quality: 'accepted', indexed: true },
      { id: 'rejected-1', page: 2, rect: [80, 180, 400, 240], rawText: '合成低质量候选', confidence: .21, quality: 'rejected', indexed: false },
    ] }] }
}

test('reader verifies linked coordinates against its extraction revision and handles same-file locator changes', async () => {
  const h = await harness()
  try {
    h.setExtractionLoader(async () => syntheticExtraction())
    h.route.query = { read: '41', page: '2', rect: '80,60,240,120', sourceRevision }
    await flush()
    assert.equal(String(h.state.reader.id), '41')
    assert.deepEqual(h.state.readerLocation.rect, [80, 60, 240, 120])
    assert.equal(h.state.readerLocation.width, 800)
    assert.equal(h.state.locationMessage, '')
    h.route.query = { ...h.route.query, rect: '80,180,400,240', sourceRevision: 'b'.repeat(64) }
    await flush()
    assert.equal(h.state.readerLocation.page, 2)
    assert.equal(h.state.readerLocation.rect, null)
    assert.match(h.state.locationMessage, /版本已变化/)
  } finally { await h.close() }
})

test('updated Word structure rejects old block links and focuses a matching pipeline only after layout is ready', async () => {
  const h = await harness()
  try {
    const pipelineVersion = 'document-ingestion-v3-layout', focused = []
    const artifact = { status: 'ok', sourceSha256: sourceRevision, pipelineVersion, pages: [{ page: 1, coordinateUnit: 'none', blocks: [{ id: 'p1-b2', type: 'para', text: '合成新版块' }] }] }
    h.setExtractionLoader(async () => artifact)
    h.state.blockReader = { focusBlock: (...args) => focused.push(args) }
    for (const sourcePipeline of [undefined, 'document-ingestion-v2']) {
      h.route.query = { read: '41', page: '1', blockId: 'p1-b2', sourceRevision, ...(sourcePipeline ? { sourcePipeline } : {}) }
      await flush()
      assert.equal(h.state.readerLocation.blockId, '')
      assert.match(h.state.locationMessage, /抽取结构已更新，请重新检索定位/)
      assert.equal(h.state.readerTab, 'doc')
      assert.deepEqual(focused, [])
    }
    const pendingLayout = deferred()
    h.setLayoutLoader(() => pendingLayout.promise)
    h.route.query = { ...h.route.query, sourcePipeline: pipelineVersion }
    await flush()
    assert.equal(h.state.readerTab, 'text')
    assert.equal(h.state.markdownMode, 'blocks')
    assert.deepEqual(focused, [])
    pendingLayout.resolve(artifact)
    await flush()
    assert.equal(h.state.locationMessage, '')
    assert.deepEqual(focused, [['p1-b2', 1]])
    assert.ok(h.state.readerSourceHref.includes(`sourcePipeline=${pipelineVersion}`))
  } finally { await h.close() }
})

test('a slower extraction report cannot replace a newer file or draw its rectangle after close', async () => {
  const h = await harness()
  try {
    const old = deferred()
    h.setExtractionLoader(id => id === 41 ? old.promise : Promise.resolve(syntheticExtraction('b'.repeat(64))))
    await h.state.openReader({ id: 41, ext: 'pdf' }, { page: 2, rect: [80, 60, 240, 120], sourceRevision })
    await h.state.openReader({ id: 42, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    old.resolve(syntheticExtraction())
    await flush()
    assert.equal(h.state.reader.id, 42)
    assert.equal(h.state.readerExtraction.sourceSha256, 'b'.repeat(64))
    assert.equal(h.state.readerLocation, null)
    const late = deferred()
    h.setExtractionLoader(() => late.promise)
    await h.state.openReader({ id: 43, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    h.state.closeReader()
    late.resolve(syntheticExtraction())
    await flush()
    assert.equal(h.state.reader, null)
    assert.equal(h.state.readerExtraction, null)
  } finally { await h.close() }
})

test('report filters retain rejected candidates, bound rendered blocks, and locate a selected block', async () => {
  const h = await harness()
  try {
    h.setExtractionLoader(async () => syntheticExtraction())
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    assert.match(h.state.ocrCapabilityLabel, /未启用/)
    assert.deepEqual(h.state.visibleExtractionRows.map(block => block.id), ['rejected-1'])
    assert.equal(h.state.visibleExtractionRows[0].id, 'rejected-1')
    const block = h.state.visibleExtractionRows[0]
    await h.state.openExtractionBlock(block)
    assert.equal(h.state.readerTab, 'doc')
    assert.deepEqual(h.state.readerLocation.rect, [80, 180, 400, 240])
    assert.equal(h.state.readerLocation.height, 600)
    h.state.readerExtraction = { ...syntheticExtraction(), pages: [{ page: 1, blocks: Array.from({ length: 53 }, (_, id) => ({ id: String(id), cleanText: '合成块', indexed: true })) }] }
    h.state.blockFilter = 'indexed'
    await flush()
    assert.equal(h.state.visibleExtractionRows.length, 20)
    h.state.blockPage = 3
    assert.equal(h.state.visibleExtractionRows.length, 13)
    h.state.blockFilter = 'rejected'
    await flush()
    assert.equal(h.state.blockPage, 1)
    assert.equal(h.state.visibleExtractionRows.length, 0)
  } finally { await h.close() }
})

test('published and pending report buttons open a PDF page when the region cannot be highlighted', async () => {
  const h = await harness()
  const published = syntheticExtraction()
  published.pages[0].blocks = [{ id: 'original-page-only', indexed: false, quality: 'rejected' }]
  const candidate = syntheticExtraction()
  candidate.pages[0].width = 0
  candidate.pages[0].blocks = [{ id: 'invalid-region', rect: [20, 40, 100, 70], indexed: false, quality: 'rejected' }]
  let focused = 0
  try {
    h.setExtractionLoader(async () => ({ ...published, pendingUpgrade: true, scanCandidate: candidate }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.pdfReader = { focusSource: () => focused++ }
    for (const [version, id] of [['published', 'original-page-only'], ['candidate', 'invalid-region']]) {
      h.state.switchReaderTab('extraction')
      await flush()
      h.state.selectExtractionReport(version)
      await flush()
      const block = h.state.extractionRows[0]
      assert.equal(block.id, id)
      await h.state.openExtractionBlock(block)
      assert.equal(h.state.readerTab, 'doc')
      assert.equal(h.state.readerLocation.page, 2)
      assert.equal(h.state.readerLocation.rect, null)
      assert.equal(h.state.readerLocation.blockId, '')
      assert.match(h.state.locationMessage, /原文页/)
    }
    assert.equal(focused, 2)
    assert.deepEqual(h.markdownCalls, [])
    assert.deepEqual(h.layoutCalls, [])
  } finally { await h.close() }
})

test('re-extracting an open source refreshes its report and clears coordinates from the old revision', async () => {
  const h = await harness()
  try {
    h.setExtractionLoader(async () => syntheticExtraction())
    await h.state.openReader({ id: 41, ext: 'pdf' }, { page: 2, rect: [80, 60, 240, 120], sourceRevision })
    await flush()
    h.state.switchReaderTab('extraction')
    h.setExtractionLoader(async () => syntheticExtraction('b'.repeat(64)))
    await h.state.onReextract(h.state.reader)
    await flush()
    assert.equal(h.state.readerExtraction.sourceSha256, 'b'.repeat(64))
    assert.equal(h.state.readerLocation, null)
    assert.equal(h.state.readerTab, 'extraction')
    assert.equal(h.state.isReextracting(h.state.reader), false)
    assert.equal(h.extractionCalls.length, 2)
  } finally { await h.close() }
})

test('a failed report leaves the original readable and retry verifies a pending source rectangle', async () => {
  const h = await harness()
  try {
    h.setExtractionLoader(() => Promise.reject(new Error('合成报告暂不可用')))
    await h.state.openReader({ id: 41, ext: 'pdf' }, { page: 2, rect: [80, 60, 240, 120], sourceRevision })
    await flush()
    assert.equal(h.state.readerTab, 'doc')
    assert.equal(h.state.readerLocation.rect, null)
    assert.match(h.state.extractionError, /合成报告暂不可用/)
    assert.match(h.state.locationMessage, /未高亮/)
    h.setExtractionLoader(async () => syntheticExtraction())
    await h.state.ensureExtraction(true)
    assert.deepEqual(h.state.readerLocation.rect, [80, 60, 240, 120])
    assert.equal(h.state.locationMessage, '')
    assert.equal(h.state.extractionError, '')
  } finally { await h.close() }
})

test('image readers select the report-bound TIFF frame, with raw fallback for legacy metadata', async () => {
  const h = await harness()
  try {
    h.setExtractionLoader(async () => syntheticExtraction())
    await h.state.openReader({ id: 41, ext: 'tiff' }, { page: 2, rect: [80, 60, 240, 120], sourceRevision })
    await flush()
    assert.equal(h.state.docKind, 'image')
    assert.equal(h.state.imageOriginalSource, `/api/files/41/extraction-page-image?page=2&sourceRevision=${sourceRevision}`)
    const link = new URL(h.state.readerSourceHref, 'http://synthetic.local')
    assert.equal(link.searchParams.get('page'), '2')
    assert.equal(link.searchParams.get('sourceRevision'), sourceRevision)
    h.state.readerExtraction = { status: 'not_processed', pages: [], report: null }
    assert.equal(h.state.imageOriginalSource, '/api/files/41/raw')
  } finally { await h.close() }
})

test('structured Markdown loads lazily, exports the saved version and offers conversion for old artifacts', async () => {
  const h = await harness()
  const previousNavigator = Object.getOwnPropertyDescriptor(globalThis, 'navigator')
  const copied = []
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { clipboard: { async writeText(text) { copied.push(text) } } } })
  try {
    await h.state.openReader({ id: 41, ext: 'pdf', originName: '合成论文.pdf' })
    assert.equal(h.markdownCalls.length, 0)
    h.state.switchReaderTab('text')
    await flush()
    assert.equal(h.state.markdownMissing, false)
    assert.match(h.state.readerMarkdown.markdown, /合成保存正文/)
    await h.state.copyMarkdown()
    assert.deepEqual(copied, ['# 合成保存正文'])
    await h.state.downloadMarkdown(false)
    await h.state.downloadMarkdown(true)
    assert.deepEqual(h.downloadCalls.map(call => call.name), ['合成论文.md', '合成论文-markdown.zip'])
    h.state.readerMarkdown = { status: 'ok', format: null, markdown: '旧正文' }
    assert.equal(h.state.markdownMissing, true)
    await h.state.copyMarkdown()
    assert.equal(copied.length, 1)
  } finally {
    await h.close()
    if (previousNavigator) Object.defineProperty(globalThis, 'navigator', previousNavigator)
    else delete globalThis.navigator
  }
})

test('opening a document and its Markdown preview defers layout, plain text and the quality report', async () => {
  const h = await harness()
  try {
    const markdown = '- [跳转原件第 12 页](#source-page-12)\n\n'
    const pages = Array.from({ length: 12 }, (_, index) => ({ page: index + 1, coordinateUnit: 'pt', blocks: [] }))
    const body = pages.map(page => `<a id="source-page-${page.page}"></a>\n\n###### 原件第 ${page.page} 页\n\n${page.page === 1 ? markdown : ''}合成页 ${page.page}`).join('\n\n')
    h.setMarkdownLoader(async () => ({ ...versionedMarkdown('published'), markdown: body, pages, report: { totalPages: 12 } }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    await flush()
    assert.deepEqual([h.markdownCalls.length, h.extractionCalls.length, h.layoutCalls.length, h.writes.length], [0, 0, 0, 0])
    h.state.switchReaderTab('text')
    await flush()
    assert.deepEqual([h.markdownCalls.length, h.extractionCalls.length, h.layoutCalls.length, h.writes.length], [1, 0, 0, 0])
    assert.equal(h.state.blockViewOpened, false)
    assert.equal(h.state.markdownPreviewOpened, true)
    const firstSection = h.state.renderReaderMarkdownSection(0)
    assert.match(firstSection.html, /合成页 8</)
    assert.doesNotMatch(firstSection.html, /合成页 12</)
    const jumps = []
    h.state.markdownPreview = { jumpToSection(index, anchorId) { jumps.push([index, anchorId]) } }
    const article = { querySelectorAll() { return [] } }
    const link = { getAttribute() { return '#source-page-12' } }
    await h.state.onMarkdownClick({ preventDefault() {}, target: { closest(selector) {
      if (selector === '.structured-markdown') return article
      return selector.startsWith('a[') ? link : null
    } } })
    assert.deepEqual(jumps, [[1, 'source-page-12']])
    h.state.rememberVisibleMarkdownSection(1)
    assert.equal(h.state.markdownSectionPage, 2)
    h.state.switchReaderTab('doc')
    await flush()
    assert.equal(h.state.markdownPreviewOpened, true)
    assert.equal(h.state.showMarkdownPreview, false)
    h.state.switchReaderTab('text')
    assert.match(h.state.markdownSectionSource, /合成页 12/)
    h.state.markdownMode = 'blocks'
    await flush()
    assert.equal(h.state.blockViewOpened, true)
    assert.deepEqual([h.markdownCalls.length, h.extractionCalls.length, h.layoutCalls.length, h.writes.length], [1, 0, 0, 0])
    h.state.switchReaderTab('extraction')
    await flush()
    assert.deepEqual(h.extractionCalls, [41])
  } finally { await h.close() }
})

function versionedMarkdown(version = 'candidate', overrides = {}) {
  const candidate = version === 'candidate'
  const markdown = candidate ? 'Synthetic latest text\n\n$$x+2$$' : 'Synthetic published text'
  const block = candidate
    ? { id: 'same-id', type: 'formula', latex: 'x+2', latexStatus: 'needs_review', quality: 'uncertain_formula', indexed: false,
      markdown: '$$x+2$$', markdownStart: markdown.indexOf('$$'), markdownEnd: markdown.length, rect: [10, 20, 60, 40] }
    : { id: 'same-id', type: 'para', cleanText: markdown, quality: 'accepted', indexed: true, markdown, markdownStart: 0, markdownEnd: markdown.length }
  return { status: 'ok', format: 'markdown', sourceSha256: 'a'.repeat(64), pipelineVersion: 'document-ingestion-v5-scan-hq2',
    selectedVersion: version, artifactRevision: (candidate ? 'b' : 'c').repeat(64), candidateAvailable: true, publishedAvailable: true,
    markdown, indexedMarkdown: 'Synthetic published retrieval', assets: [],
    pages: [{ page: candidate ? 2 : 1, width: 600, height: 800, coordinateUnit: 'pt', method: 'ocr', blocks: [block] }],
    report: { totalPages: 2, processedPages: 2, partial: candidate },
    reviewSummary: { formulaCount: candidate ? 1 : 0, otherCount: 0, total: candidate ? 1 : 0, complete: true },
    retrievalReview: { required: true, canPublish: false, blockers: ['请先核对公式'], candidateArtifactRevision: 'b'.repeat(64), candidateSourceRevision: 'a'.repeat(64) },
    ...overrides }
}

test('latest scan owns preview, layout, review metadata and both pinned exports without publishing', async () => {
  const h = await harness()
  const candidate = versionedMarkdown()
  const published = versionedMarkdown('published')
  try {
    h.setMarkdownLoader(async (_, version) => version === 'published' ? published : candidate)
    h.setExtractionLoader(async () => ({ ...published, pendingUpgrade: true, scanCandidate: candidate }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('text')
    await flush()
    assert.deepEqual(h.markdownVersionCalls, [{ id: 41, version: 'latest' }])
    assert.equal(h.state.markdownIsCandidate, true)
    assert.equal(h.state.markdownArtifact.pages[0].page, 2)
    assert.equal(h.state.readerLayout.pages[0].blocks[0].latex, 'x+2')
    const { html, reviewCount } = h.state.renderReaderMarkdownSection(0)
    assert.equal(reviewCount, 1)
    assert.match(html, /待核对：公式转写/)
    assert.equal(h.layoutCalls.length, 0)
    await h.state.processReaderMedia()
    await h.state.downloadMarkdown(false)
    await h.state.downloadMarkdown(true)
    const exports = h.writes.filter(call => call.action === 'downloadMarkdown')
    assert.equal(exports.length, 2)
    assert.ok(exports.every(call => call.selection.version === 'candidate' && call.selection.sourceRevision === candidate.sourceSha256 && call.selection.artifactRevision === candidate.artifactRevision))
    assert.equal(h.writes.some(call => ['processMedia', 'publishScan', 'reviewExtractionBlock'].includes(call.action)), false)
  } finally { await h.close() }
})

test('rapid version switches discard old Markdown and layout even for an identical source revision', async () => {
  const h = await harness()
  const old = deferred()
  try {
    h.setMarkdownLoader((_, version) => version === 'latest' ? old.promise : Promise.resolve(versionedMarkdown('published')))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    const pending = h.state.ensureMarkdown()
    await h.state.selectMarkdownVersion('published')
    old.resolve(versionedMarkdown())
    await pending
    assert.equal(h.state.readerMarkdown.selectedVersion, 'published')
    assert.equal(h.state.readerLayout.pages[0].page, 1)
    assert.equal(h.state.markdownLoading, false)
    assert.equal(h.state.renderReaderMarkdownSection(0).reviewCount, 0)
    await h.state.openReader({ id: 42, ext: 'pdf' })
    assert.equal(h.state.markdownVersion, 'latest')
    assert.equal(h.state.readerLayout, null)
  } finally { await h.close() }
})

test('structured Markdown restores the final visible position by file, version and source revision', async () => {
  const previousStorage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  const values = new Map()
  Object.defineProperty(globalThis, 'localStorage', { configurable: true,
    value: { getItem: key => values.get(key), setItem: (key, value) => values.set(key, value) } })
  const h = await harness()
  try {
    const pages = Array.from({ length: 18 }, (_, index) => ({ page: index + 1, coordinateUnit: 'pt', blocks: [] }))
    const body = (largeFirstPage = false) => pages.map(({ page }) =>
      `<a id="source-page-${page}"></a>\n\n###### 原件第 ${page} 页\n\n${page === 1 && largeFirstPage ? '合'.repeat(31000) : '合成正文'}`).join('\n\n')
    let published = versionedMarkdown('published', { markdown: body(), pages, report: { totalPages: 18 } })
    const candidate = versionedMarkdown('candidate', { markdown: body(), pages, report: { totalPages: 18 } })
    const row = { id: 41, ext: 'pdf' }
    h.setMarkdownLoader(async (_, version) => version === 'candidate' ? candidate : published)
    const openPreview = async (file = row) => {
      await h.state.openReader(file)
      h.state.switchReaderTab('text')
      await flush()
    }
    function capture(position) {
      const artifact = h.state.markdownArtifact
      h.state.markdownPreview = { captureReadingPosition: key => key === artifact ? position : null }
    }
    await openPreview()
    assert.equal(h.state.initialMarkdownPosition, null)
    const first = { sectionIndex: 1, anchorId: 'source-page-12', offset: 218 }
    const final = { ...first, offset: 355 }
    h.state.trackMarkdownReadingPosition(first)
    capture(final)
    h.state.closeReader()
    await openPreview()
    assert.deepEqual(h.state.initialMarkdownPosition, final)

    await openPreview({ ...row, id: 42 })
    assert.equal(h.state.initialMarkdownPosition, null)
    await openPreview()
    assert.deepEqual(h.state.initialMarkdownPosition, final)
    await h.state.selectMarkdownVersion('candidate')
    assert.equal(h.state.initialMarkdownPosition, null)
    const candidatePosition = { sectionIndex: 0, anchorId: 'source-page-4', offset: 190 }
    capture(candidatePosition)
    window.dispatchEvent(new Event('pagehide'))
    capture(null)
    h.state.closeReader()
    await openPreview()
    await h.state.selectMarkdownVersion('candidate')
    assert.deepEqual(h.state.initialMarkdownPosition, candidatePosition)
    const hiddenPosition = { ...candidatePosition, offset: 260 }
    capture(hiddenPosition)
    h.state.switchReaderTab('doc')
    capture(null)
    h.state.trackMarkdownReadingPosition({ ...candidatePosition, offset: 0 })
    h.state.switchReaderTab('text')
    await h.state.selectMarkdownVersion('published')
    assert.deepEqual(h.state.initialMarkdownPosition, final)
    await h.state.selectMarkdownVersion('candidate')
    assert.deepEqual(h.state.initialMarkdownPosition, hiddenPosition)
    h.state.closeReader()

    published = { ...published, markdown: body(true), artifactRevision: 'd'.repeat(64) }
    await openPreview()
    assert.deepEqual(h.state.initialMarkdownPosition, { sectionIndex: 2, anchorId: 'source-page-12', offset: 0 })
    published = { ...published, sourceSha256: 'e'.repeat(64) }
    await openPreview()
    assert.equal(h.state.initialMarkdownPosition, null)
  } finally {
    await h.close()
    if (previousStorage) Object.defineProperty(globalThis, 'localStorage', previousStorage)
    else delete globalThis.localStorage
  }
})

test('an obsolete pending Markdown cannot start a published layout request under the latest scan generation', async () => {
  const h = await harness()
  const published = deferred(), candidate = deferred(), legacyLayout = deferred()
  try {
    h.setMarkdownLoader((_, version) => version === 'published' ? published.promise : candidate.promise)
    h.setLayoutLoader(() => legacyLayout.promise)
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.markdownVersion = 'published'
    const oldLayout = h.state.ensureLayout()
    const latest = h.state.selectMarkdownVersion('latest')
    published.resolve({ status: 'ok', format: 'markdown', markdown: 'Synthetic legacy published Markdown', assets: [] })
    await flush()
    const layoutRequestsBeforeCandidate = h.layoutCalls.length
    candidate.resolve(versionedMarkdown())
    await latest
    legacyLayout.resolve({ status: 'ok', pages: [{ page: 1, blocks: [{ id: 'old-published', text: 'Synthetic old layout' }] }] })
    await oldLayout
    assert.equal(layoutRequestsBeforeCandidate, 0, 'the expired Markdown must not borrow the newer request generation')
    assert.equal(h.state.readerMarkdown.selectedVersion, 'candidate')
    assert.equal(h.state.readerLayout.pages[0].page, 2)
    assert.equal(h.state.readerLayout.pages[0].blocks[0].latex, 'x+2')
    assert.equal(h.state.layoutLoading, false)
  } finally { await h.close() }
})

test('main Markdown review opens and submits the exact candidate snapshot, not a newer report', async () => {
  const h = await harness()
  const candidate = versionedMarkdown()
  const newer = versionedMarkdown('candidate', {
    artifactRevision: 'e'.repeat(64),
    pages: [{ page: 2, width: 600, height: 800, coordinateUnit: 'pt',
      blocks: [{ id: 'same-id', type: 'formula', latex: 'x+99', latexStatus: 'needs_review', rect: [10, 20, 60, 40] }] }],
  })
  try {
    h.setMarkdownLoader(async () => candidate)
    h.setExtractionLoader(async () => ({ ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: newer }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    await h.state.ensureMarkdown()
    await h.state.openMarkdownReview('same-id', 2)
    assert.equal(h.state.readerTab, 'extraction')
    assert.equal(h.state.blockFilter, 'rejected')
    assert.equal(h.state.extractionRows[0].latex, 'x+2')
    assert.equal(h.state.visibleReviewEvidence.get('2:same-id').label, '原文裁图')
    await h.state.reviewExtractionItem(h.state.extractionRows[0], 'confirm', { contentType: 'formula', content: 'x+2' })
    const write = h.writes.find(call => call.action === 'reviewExtractionBlock')
    assert.equal(write.data.artifactRevision, candidate.artifactRevision)
    assert.equal(write.data.version, 'candidate')
    assert.equal(write.data.page, 2)
    assert.equal(write.data.blockId, 'same-id')
    await h.state.selectMarkdownVersion('published')
    assert.equal(h.state.reviewOperation, null)
    assert.equal(h.writes.some(call => call.action === 'publishScan'), false)
  } finally { await h.close() }
})

test('the review entry opens the review queue with formulas first and leaves retained images in the full list', async () => {
  const h = await harness()
  const hash = 'd'.repeat(64), src = `assets/${hash}.png`
  const candidate = versionedMarkdown('candidate', {
    assets: [{ name: src, sha256: hash, bytes: 68, mediaType: 'image/png' }],
    pages: [{ page: 2, blocks: [
      { id: 'uncertain-text', type: 'para', quality: 'garbled', cleanText: '合成待核对内容', indexed: false },
      { id: 'retained-image', type: 'figure', quality: 'failed', src, markdown: `![合成原图](${src})`, indexed: false },
      { id: 'formula', type: 'formula', quality: 'non_text', latexStatus: 'needs_review', latex: 'x+2', indexed: false },
      { id: 'approved', type: 'para', quality: 'accepted', indexed: true, cleanText: '合成通过正文' },
    ] }],
  })
  try {
    h.setMarkdownLoader(async () => candidate)
    await h.state.openReader({ id: 41, ext: 'pdf' })
    await h.state.ensureMarkdown()
    await h.state.openMarkdownReview()
    assert.equal(h.state.blockFilter, 'rejected')
    assert.deepEqual(h.state.visibleExtractionRows.map(block => block.id), ['formula', 'uncertain-text'])
    assert.equal(h.state.visibleReviewEvidence.size, 2)
    h.state.blockFilter = 'indexed'
    assert.deepEqual(h.state.visibleExtractionRows.map(block => block.id), ['approved'])
    h.state.blockFilter = 'all'
    assert.equal(h.state.visibleExtractionRows.find(block => block.id === 'retained-image').originalImageOnly, true)
  } finally { await h.close() }
})

test('pending formulas prefer a revision-bound new crop and other blocks retain their saved and page evidence', async () => {
  const h = await harness()
  const hash = 'd'.repeat(64), src = `assets/${hash}.png`
  const artifact = versionedMarkdown('candidate', {
    assets: [{ name: src, sha256: hash, bytes: 68, mediaType: 'image/png' }],
    pages: [{ page: 2, width: 600, height: 800, coordinateUnit: 'pt', blocks: [
      { id: 'formula+1', type: 'formula', quality: 'failed', rect: [20, 40, 240, 80], src, latexStatus: 'needs_review', latex: 'x+2' },
      { id: 'uncertain-text', type: 'para', quality: 'low_confidence', rect: [20, 100, 240, 140], cleanText: '合成低质量段落' },
      { id: 'unlocated-text', type: 'para', quality: 'garbled', cleanText: '合成无坐标段落' },
      { id: 'missing-image', type: 'figure', quality: 'failed', rect: [20, 200, 240, 290] },
    ] }],
  })
  try {
    h.setMarkdownLoader(async () => artifact)
    await h.state.openReader({ id: 41, ext: 'pdf' })
    await h.state.ensureMarkdown()
    await h.state.openMarkdownReview('formula+1', 2)
    const { urls: [saved], formulaCrop: crop } = h.state.visibleReviewEvidence.get('2:formula+1')
    assert.match(saved, /extracted-assets\//)
    const url = new URL(crop, 'http://local')
    assert.equal(url.pathname, '/api/files/41/extraction-block-image')
    assert.deepEqual(Object.fromEntries(url.searchParams), {
      page: '2', blockId: 'formula+1', sourceRevision: artifact.sourceSha256, version: 'candidate', artifactRevision: artifact.artifactRevision,
    })
    const paragraph = h.state.visibleReviewEvidence.get('2:uncertain-text')
    assert.equal(new URL(paragraph.urls[0], 'http://local').searchParams.get('exact'), 'true')
    assert.equal(paragraph.insertImageUrl, paragraph.urls[0])
    assert.equal(h.state.visibleReviewEvidence.get('2:formula+1').insertImageUrl, crop)
    const unlocated = h.state.visibleReviewEvidence.get('2:unlocated-text')
    assert.equal(unlocated.label, '原文整页')
    assert.match(unlocated.urls[0], /extraction-page-image\?page=2/)
    assert.equal(unlocated.insertImageUrl, '')
    assert.equal(h.state.visibleReviewEvidence.get('2:missing-image').keepOriginal, true)
  } finally { await h.close() }
})

test('image insertion sends the reviewed crop revision and blocks a whole-page fallback', async () => {
  const h = await harness()
  const candidate = versionedMarkdown()
  candidate.pages[0].blocks.push({ id: 'unlocated', type: 'para', quality: 'garbled', cleanText: '合成文字' })
  try {
    h.setExtractionLoader(async () => ({ ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: candidate }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    const rows = h.state.visibleExtractionRows
    const formula = rows.find(block => block.type === 'formula')
    await h.state.reviewExtractionItem(rows.find(block => block.id === 'unlocated'), 'insert-image')
    assert.deepEqual(h.writes.filter(call => call.action === 'reviewExtractionBlock'), [])
    await h.state.reviewExtractionItem(formula, 'insert-image', { cropRevision: 'd'.repeat(64) })
    assert.deepEqual(h.writes.filter(call => call.action === 'reviewExtractionBlock'), [{ action: 'reviewExtractionBlock', id: 41, data: {
      action: 'insert-image', page: formula.page, blockId: formula.id, version: 'candidate',
      sourceRevision: candidate.sourceSha256, artifactRevision: candidate.artifactRevision, cropRevision: 'd'.repeat(64),
    } }])
  } finally { await h.close() }
})

test('opening a formula in the original can adjust and save only that candidate crop', async () => {
  const candidate = versionedMarkdown()
  const autoCrop = { rect: [8, 18, 62, 42], width: 600, height: 800, coordinateUnit: 'pt', cropRevision: '1'.repeat(64) }
  const manualRect = [5, 15, 66, 45]
  const manualRevision = '2'.repeat(64)
  const h = await harness({}, {
    extractionBlockCrop: () => autoCrop,
    saveExtractionBlockCrop: () => ({ ...autoCrop, rect: manualRect, cropRevision: manualRevision }),
  })
  try {
    h.setExtractionLoader(() => ({ ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: candidate }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    const formula = h.state.visibleExtractionRows[0]
    const previous = h.state.visibleReviewEvidence.get(formula.key)
    await h.state.openReviewSource(formula)
    assert.equal(h.state.readerTab, 'doc')
    const scope = { version: 'candidate', sourceRevision: candidate.sourceSha256,
      artifactRevision: candidate.artifactRevision, page: formula.page, blockId: formula.id }
    assert.deepEqual(h.cropReads.map(({ id, scope }) => ({ id, scope })), [{ id: 41, scope }])
    assert.deepEqual(h.state.formulaCropEditor.selection.rect, autoCrop.rect)
    assert.deepEqual(h.writes, [])
    h.state.changeFormulaCrop([0, 0, 601, 800])
    assert.deepEqual(h.state.formulaCropEditor.selection.rect, autoCrop.rect)
    h.state.changeFormulaCrop(manualRect)
    await h.state.saveFormulaCrop()
    assert.deepEqual(h.writes, [{ action: 'saveExtractionBlockCrop', id: 41, data: { ...scope, rect: manualRect } }])
    assert.equal(h.state.readerTab, 'extraction')
    assert.equal(h.state.formulaCropEditor, null)
    const refreshed = h.state.visibleReviewEvidence.get(formula.key)
    assert.equal(refreshed.cropRevision, manualRevision)
    assert.notEqual(refreshed.key, previous.key)
    assert.notEqual(refreshed.recognitionKey, previous.recognitionKey)
    assert.equal(refreshed.formulaCrop, previous.formulaCrop, 'the image stays on the exact report version')
    assert.match(source, /:crop-selection="activeFormulaCropSelection"/)
    assert.match(source, /使用此裁图/)
  } finally { await h.close() }
})

test('an unlocated formula can be drawn on its exact page and leaving during the read cancels the editor', async () => {
  const candidate = versionedMarkdown()
  candidate.pages[0].blocks[0].rect = null
  const crop = deferred()
  const h = await harness({}, { extractionBlockCrop: () => crop.promise })
  try {
    h.setExtractionLoader(() => ({ ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: candidate }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    const formula = h.state.visibleExtractionRows[0]
    assert.match(h.state.visibleReviewEvidence.get(formula.key).formulaCrop, /extraction-block-image/)
    const opening = h.state.openReviewSource(formula)
    await flush()
    assert.equal(h.state.readerTab, 'doc')
    assert.equal(h.state.formulaCropEditor.loading, true)
    await h.state.cancelFormulaCrop()
    assert.equal(h.cropReads[0].signal.aborted, true)
    crop.resolve({ rect: null, width: 600, height: 800, coordinateUnit: 'pt', cropRevision: '1'.repeat(64) })
    await opening
    assert.equal(h.state.formulaCropEditor, null)
    assert.equal(h.state.readerTab, 'extraction')
    await h.state.openReviewSource(formula)
    assert.equal(h.state.formulaCropEditor.selection.rect, null)
    h.state.changeFormulaCrop([1, 2, 68, 45])
    assert.deepEqual(h.state.formulaCropEditor.selection.rect, [1, 2, 68, 45])
    assert.deepEqual(h.writes, [], 'drawing remains local until explicitly saved')
  } finally { await h.close() }
})

test('retrieval publication requires its separate confirmation and rejects version changes during review', async () => {
  const confirm = deferred()
  const h = await harness({ }, { confirm: () => confirm.promise })
  const ready = versionedMarkdown('candidate', { retrievalReview: { required: true, canPublish: true, excludedOtherCount: 3,
    blockers: [], candidateSourceRevision: 'a'.repeat(64), candidateArtifactRevision: 'b'.repeat(64) } })
  try {
    h.setMarkdownLoader(async (_, version) => version === 'published' ? versionedMarkdown('published') : ready)
    await h.state.openReader({ id: 41, ext: 'pdf' })
    await h.state.ensureMarkdown()
    assert.equal(h.writes.some(call => call.action === 'publishScan'), false)
    const stale = h.state.publishReviewedScan()
    await flush()
    assert.match(h.prompts[0][0], /3 处待核对内容会被排除/)
    await h.state.selectMarkdownVersion('published')
    confirm.resolve()
    await stale
    assert.equal(h.writes.some(call => call.action === 'publishScan'), false)
    await h.state.selectMarkdownVersion('latest')
    await h.state.publishReviewedScan()
    assert.deepEqual(h.writes.filter(call => call.action === 'publishScan'), [{ action: 'publishScan', id: 41,
      data: { sourceRevision: 'a'.repeat(64), artifactRevision: 'b'.repeat(64) } }])
  } finally { await h.close() }
})

test('unpreserved published formulas use the existing pending list and retain into the pinned clean draft', async () => {
  const operation = deferred()
  const h = await harness({}, { resolvePublishedFormula: () => operation.promise })
  const formula = { page: 2, blockId: 'old-formula', latex: 'x+1', rect: [10, 20, 60, 40], canUsePublished: true, canBulkRetain: true }
  const conflict = { ...formula, blockId: 'conflict', canBulkRetain: false }
  const basis = versionedMarkdown()
  const draft = { ...basis, retrievalReview: { ...basis.retrievalReview, publishedArtifactRevision: 'c'.repeat(64), unpreservedFormulas: [formula, conflict] } }
  const updated = { ...draft, artifactRevision: 'd'.repeat(64), retrievalReview: { ...draft.retrievalReview,
    candidateArtifactRevision: 'd'.repeat(64), canPublish: true, unpreservedFormulas: [] } }
  let selectedDraft = draft
  try {
    h.setMarkdownLoader(async () => selectedDraft)
    h.setExtractionLoader(async () => ({ ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: selectedDraft }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('text')
    await h.state.ensureMarkdown()
    assert.equal(h.state.canPublishSelectedScan, false)
    await h.state.openPublicationFormulaReview()
    assert.equal(h.state.readerTab, 'extraction')
    assert.equal(h.state.reviewVersion, 'candidate')
    assert.equal(h.state.blockFilter, 'rejected')
    assert.equal(h.state.candidateReviewCount, 3)
    assert.deepEqual(h.state.visibleExtractionRows.map(row => row.publicationFormula?.blockId || row.id), ['old-formula', 'conflict', 'same-id'])
    const crop = new URL(h.state.publicationFormulaCropUrl(formula), 'http://localhost').searchParams
    assert.equal(crop.get('version'), 'published')
    assert.equal(crop.get('artifactRevision'), 'c'.repeat(64))
    await h.state.openPublishedFormulaSource(formula)
    assert.equal(h.state.readerTab, 'doc')
    assert.deepEqual(h.state.readerLocation.rect, formula.rect)
    await h.state.returnToPublicationRecovery()
    assert.equal(h.state.readerTab, 'extraction')
    assert.equal(h.state.blockFilter, 'rejected')
    const retain = h.state.resolvePublicationFormula(formula, 'published')
    assert.equal(h.state.canRetainPublishedFormula, false)
    await h.state.resolvePublicationFormula(conflict, 'published')
    assert.deepEqual(h.writes, [{ action: 'resolvePublishedFormula', id: 41, data: {
      page: 2, blockId: 'old-formula', sourceRevision: 'a'.repeat(64), artifactRevision: 'b'.repeat(64), publishedArtifactRevision: 'c'.repeat(64),
      choice: 'published',
    } }])
    selectedDraft = updated
    operation.resolve({ retained: 1, artifactRevision: 'd'.repeat(64) })
    await retain
    assert.deepEqual(h.state.visibleExtractionRows.map(row => row.id), ['same-id'])
    assert.equal(h.markdownCalls.length, 1)
    await h.state.returnToPublicationDraft()
    assert.equal(h.state.readerMarkdown.artifactRevision, 'd'.repeat(64))
    assert.equal(h.state.canPublishSelectedScan, true)
    assert.equal(h.writes.some(call => call.action === 'publishScan'), false)
  } finally { await h.close() }
})

test('formula markers already covered by the same current code are reviewed once without writing new content', async () => {
  const code = 'while ready:\n    next = P(t + 1)'
  const coveringContent = { blockId: 'current-code', type: 'code', text: code, groupKey: 'code-region-2', count: 3 }
  const markers = ['old-a', 'old-b', 'old-c'].map(blockId => ({ page: 2, blockId, latex: 'P(t+1)',
    coveringContent, canRecognize: true, canUsePublished: true, canBulkRetain: true }))
  const basis = versionedMarkdown()
  const draft = { ...basis, pages: [{ ...basis.pages[0], blocks: [{ id: 'current-code', type: 'code', cleanText: code,
    quality: 'accepted', indexed: true }] }], retrievalReview: { ...basis.retrievalReview,
    publishedArtifactRevision: 'c'.repeat(64), unpreservedFormulas: markers } }
  let selectedDraft = draft
  const h = await harness({}, { resolvePublishedFormula: () => {
    selectedDraft = { ...draft, artifactRevision: 'd'.repeat(64), retrievalReview: { ...draft.retrievalReview,
      candidateArtifactRevision: 'd'.repeat(64), unpreservedFormulas: [] } }
    return { artifactRevision: 'd'.repeat(64) }
  } })
  try {
    h.setMarkdownLoader(async () => selectedDraft)
    h.setExtractionLoader(async () => ({ ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: selectedDraft }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('text')
    await h.state.ensureMarkdown()
    assert.equal(h.state.markdownUnpreservedCount, 1)
    await h.state.openPublicationFormulaReview()
    assert.equal(h.state.candidateReviewCount, 1)
    assert.equal(h.state.bulkPublicationFormulaCount, 0)
    assert.deepEqual(h.state.visibleExtractionRows.map(row => row.publicationFormula), [markers[0]])
    await h.state.resolvePublicationFormula(markers[0], 'published')
    await h.state.recognizePublicationFormula(markers[0], 'vision')
    assert.deepEqual(h.writes, [])
    await h.state.resolvePublicationFormula(markers[0], 'content')
    assert.deepEqual(h.writes, [{ action: 'resolvePublishedFormula', id: 41, data: {
      page: 2, blockId: 'old-a', choice: 'content', sourceRevision: 'a'.repeat(64), artifactRevision: 'b'.repeat(64),
      publishedArtifactRevision: 'c'.repeat(64),
    } }])
    assert.equal(h.state.candidateReviewCount, 0)
    assert.deepEqual(h.state.reportExtraction.pages[0].blocks, draft.pages[0].blocks)
  } finally { await h.close() }
})

test('excluding old formula markers confirms the group, pins both revisions and leaves current code in the draft', async () => {
  const code = { id: 'current-code', type: 'code', cleanText: 'next = P(t + 1)', quality: 'accepted', indexed: true }
  const coveringContent = { blockId: code.id, type: 'code', text: code.cleanText, groupKey: 'synthetic-group', count: 2 }
  const markers = ['old-a', 'old-b'].map(blockId => ({ page: 2, blockId, latex: 'P(t+1)', coveringContent, canExclude: true }))
  const single = { page: 2, blockId: 'old-single', latex: 'P(t)', canExclude: true }
  const blocked = { page: 2, blockId: 'old-blocked', latex: 'x+1', canExclude: false }
  const basis = versionedMarkdown()
  const draft = { ...basis, pages: [{ ...basis.pages[0], blocks: [code] }], retrievalReview: { ...basis.retrievalReview,
    publishedArtifactRevision: 'c'.repeat(64), unpreservedFormulas: [...markers, single, blocked] } }
  const metadata = { id: 'excluded-proof', type: 'published_formula_exclusion', indexed: false }
  const confirmation = deferred()
  let selectedDraft = draft
  let cancel = true
  const h = await harness({}, {
    confirm: async () => {
      if (cancel) throw new Error('cancel')
      await confirmation.promise
    },
    resolvePublishedFormula: () => {
      selectedDraft = { ...draft, artifactRevision: 'd'.repeat(64), pages: [{ ...draft.pages[0], blocks: [code, metadata] }],
        retrievalReview: { ...draft.retrievalReview, candidateArtifactRevision: 'd'.repeat(64), unpreservedFormulas: [single, blocked] } }
      return { artifactRevision: 'd'.repeat(64) }
    },
  })
  try {
    h.setExtractionLoader(async () => ({ ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: selectedDraft }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    await h.state.openPublicationFormulaReview()
    await h.state.resolvePublicationFormula(blocked, 'exclude')
    assert.deepEqual(h.prompts, [])
    await h.state.resolvePublicationFormula(single, 'exclude')
    assert.match(h.prompts[0][0], /这条旧公式标记/)
    assert.deepEqual(h.writes, [])

    cancel = false
    const focus = []
    h.state.extractionBlockList = { children: [{ focus: options => focus.push(options) }] }
    const pending = h.state.resolvePublicationFormula(markers[0], 'exclude')
    await flush()
    assert.equal(h.prompts[1][1], '排除旧公式标记')
    assert.equal(h.prompts[1][2].confirmButtonText, '确认排除')
    assert.match(h.prompts[1][0], /2 条旧公式标记.*当前清洗内容会保留/)
    assert.deepEqual(h.writes, [])
    confirmation.resolve()
    await pending

    assert.deepEqual(h.writes, [{ action: 'resolvePublishedFormula', id: 41, data: {
      page: 2, blockId: 'old-a', choice: 'exclude', sourceRevision: 'a'.repeat(64), artifactRevision: 'b'.repeat(64),
      publishedArtifactRevision: 'c'.repeat(64),
    } }])
    assert.equal(h.state.candidateReviewCount, 2)
    assert.deepEqual(h.state.visibleExtractionRows.map(row => row.publicationFormula), [single, blocked])
    assert.deepEqual(h.state.extractionRows.map(row => row.id), [code.id])
    assert.deepEqual(h.state.reportExtraction.pages[0].blocks[0], code)
    assert.deepEqual(focus, [{ preventScroll: true }])
  } finally { await h.close() }
})

test('bulk retention follows only the recoverable scope and a conflicting recognized formula requires its own confirmation', async () => {
  const h = await harness({}, { retainPublishedFormula: async () => ({ retained: 2 }) })
  const basis = versionedMarkdown()
  const formulas = [
    { page: 2, blockId: 'a', latex: 'x+1', canUsePublished: true, canBulkRetain: true },
    { page: 2, blockId: 'b', latex: 'x+2', canUsePublished: true, canBulkRetain: true },
    { page: 2, blockId: 'c', latex: 'x-1', candidateBlockId: 'current-c', candidateLatex: 'x+1', canUsePublished: true, canBulkRetain: false },
  ]
  try {
    const draft = { ...basis, retrievalReview: { ...basis.retrievalReview,
      publishedArtifactRevision: 'c'.repeat(64), unpreservedFormulas: formulas } }
    h.setExtractionLoader(async () => ({ ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: draft }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await h.state.ensureExtraction()
    assert.equal(h.state.reviewVersion, 'candidate')
    assert.equal(h.markdownCalls.length, 0)
    await h.state.retainPublishedFormula()
    assert.match(h.prompts[0][0], /2 条/)
    assert.deepEqual(h.writes, [{ action: 'retainPublishedFormula', id: 41, data: {
      allRecoverable: true, sourceRevision: 'a'.repeat(64), artifactRevision: 'b'.repeat(64), publishedArtifactRevision: 'c'.repeat(64),
    } }])
    await h.state.resolvePublicationFormula(formulas[2], 'published')
    assert.equal(h.prompts[1][1], '用已发布公式替换当前公式')
    assert.equal(h.writes[1].data.blockId, 'c')
    assert.equal(h.writes[1].data.allRecoverable, undefined)
  } finally { await h.close() }
})

test('keeping both formulas is a confirmed individual action pinned to both revisions', async () => {
  const confirmation = deferred()
  const h = await harness({}, { confirm: () => confirmation.promise, retainPublishedFormula: async () => ({ retained: 1 }) })
  const basis = versionedMarkdown()
  const overlap = { page: 2, blockId: 'old-overlap', latex: 'x+1', canRetain: false, canBulkRetain: false,
    canRetainAlongside: true, overlappingFormulaCount: 2 }
  try {
    const draft = { ...basis, retrievalReview: { ...basis.retrievalReview,
      publishedArtifactRevision: 'c'.repeat(64), unpreservedFormulas: [overlap] } }
    h.setExtractionLoader(async () => ({ ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: draft }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    await h.state.openPublicationFormulaReview()
    await h.state.resolvePublicationFormula(overlap, 'published')
    await h.state.retainPublishedFormula()
    assert.deepEqual(h.prompts, [])
    const pending = h.state.retainPublishedFormula(overlap)
    await flush()
    assert.equal(h.prompts[0][1], '保留两版公式')
    assert.match(h.prompts[0][0], /可能会看到重复公式/)
    assert.deepEqual(h.writes, [])
    confirmation.resolve()
    await pending
    assert.deepEqual(h.writes, [{ action: 'retainPublishedFormula', id: 41, data: {
      page: 2, blockId: 'old-overlap', keepBoth: true, sourceRevision: 'a'.repeat(64), artifactRevision: 'b'.repeat(64),
      publishedArtifactRevision: 'c'.repeat(64),
    } }])
  } finally { await h.close() }
})

test('choosing the current formula and confirming mixed recognition use independent scoped review actions', async () => {
  const recognized = '合成公式\n\n$$\nx+4\n$$\n\n$$\ny+5\n$$'
  const h = await harness({}, { multimodalCapability: { available: true },
    recognizePublishedFormula: () => ({ content: recognized, contentType: 'markdown', method: 'vision' }) })
  const basis = versionedMarkdown()
  const formula = { page: 2, blockId: 'old-formula', latex: 'x+1', rect: [10, 20, 60, 40],
    candidateBlockId: 'same-id', canUseCandidate: true, canRecognize: true }
  const extraction = { ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: {
    ...basis, retrievalReview: { ...basis.retrievalReview, publishedArtifactRevision: 'c'.repeat(64), unpreservedFormulas: [formula] },
  } }
  try {
    h.setExtractionLoader(async () => extraction)
    await h.state.openReader({ id: 41, ext: 'pdf' })
    await h.state.openPublicationFormulaReview()
    await flush()
    assert.equal(h.state.candidateReviewCount, 1)
    await h.state.showExtractionReview('same-id', 2)
    assert.deepEqual(h.state.visibleExtractionRows.map(row => row.publicationFormula?.blockId), ['old-formula'])
    assert.equal(await h.state.recognizePublicationFormula(formula, 'unknown'), null)
    const result = await h.state.recognizePublicationFormula(formula, 'vision')
    const scope = { sourceRevision: 'a'.repeat(64), artifactRevision: 'b'.repeat(64), publishedArtifactRevision: 'c'.repeat(64),
      page: 2, blockId: 'old-formula' }
    assert.deepEqual(h.writes, [{ action: 'recognizePublishedFormula', id: 41, data: { ...scope, method: 'vision' } }])
    await h.state.resolvePublicationFormula(formula, 'recognized', { content: '合成文字', contentType: 'text' })
    assert.equal(h.writes.length, 1)
    await h.state.resolvePublicationFormula(formula, 'recognized', result)
    await h.state.resolvePublicationFormula(formula, 'candidate')
    assert.deepEqual(h.writes.slice(1), [
      { action: 'resolvePublishedFormula', id: 41, data: { ...scope, choice: 'recognized', contentType: 'markdown', content: recognized } },
      { action: 'resolvePublishedFormula', id: 41, data: { ...scope, choice: 'candidate' } },
    ])
    assert.equal(h.markdownCalls.length, 0)
  } finally { await h.close() }
})

test('old Markdown responses cannot replace a newer reader file', async () => {
  const h = await harness()
  try {
    const old = deferred()
    h.setMarkdownLoader(id => id === 41 ? old.promise : Promise.resolve({ status: 'ok', format: 'markdown', markdown: '# 当前文件', assets: [] }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    const pending = h.state.ensureMarkdown()
    await h.state.openReader({ id: 42, ext: 'pdf' })
    await h.state.ensureMarkdown()
    old.resolve({ status: 'ok', format: 'markdown', markdown: '# 旧文件' })
    await pending
    assert.equal(h.state.reader.id, 42)
    assert.equal(h.state.readerMarkdown.markdown, '# 当前文件')
  } finally { await h.close() }
})

test('explicit media jobs reject duplicate clicks, retain partial status and refresh only the open view', async () => {
  const h = await harness()
  try {
    const pending = deferred()
    h.setMediaLoader(() => pending.promise)
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('text')
    await flush()
    await h.state.processReaderMedia()
    await h.state.processReaderMedia()
    assert.equal(h.state.mediaBusy, true)
    assert.equal(h.writes.filter(call => call.action === 'processMedia').length, 1)
    h.setMarkdownLoader(async () => ({ status: 'ok', format: 'markdown', markdown: '# 媒体处理后的保存版本', assets: [] }))
    pending.resolve({ id: 'media-job-1', status: 'partial', done: 1, total: 1, failed: 0 })
    await flush()
    assert.equal(h.state.mediaJob.status, 'partial')
    assert.equal(h.state.mediaBusy, false)
    assert.match(h.state.readerMarkdown.markdown, /媒体处理后/)
    assert.equal(h.extractionCalls.length, 0)
    const count = h.markdownCalls.length
    await h.state.onFormulaPersisted({ fileId: 99 })
    assert.equal(h.markdownCalls.length, count)
    await h.state.onFormulaPersisted({ fileId: 41 })
    assert.equal(h.markdownCalls.length, count + 1)
  } finally { await h.close() }
})

test('structured OCR starts only by request on supported files and refreshes the matching saved report', async () => {
  const pending = deferred()
  const h = await harness({}, { structureCapability: { configured: true, available: true }, structureLoader: () => pending.promise })
  try {
    await h.state.openReader({ id: 40, ext: 'svg' })
    await h.state.processReaderStructure()
    assert.equal(h.state.structureSupported, false)
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    assert.equal(h.state.structureSupported, true)
    assert.equal(h.state.structureCapabilityLabel, '可用')
    assert.deepEqual(h.writes.filter(call => call.action === 'processStructure'), [])
    await Promise.all([h.state.processReaderStructure(), h.state.processReaderStructure()])
    await h.state.onReextract({ id: 41 })
    assert.deepEqual(h.writes.filter(call => ['processStructure', 'startExtraction'].includes(call.action)), [{ action: 'processStructure', id: '41', resume: false }])
    assert.equal(h.state.isStructuring({ id: 41 }), true)
    assert.equal(h.state.isStructuring({ id: 40 }), false)
    assert.deepEqual(h.structureJobCalls, ['structure-job-1'])
    h.setMarkdownLoader(async () => ({ status: 'ok', format: 'markdown', markdown: '# 结构化扫描正文', assets: [] }))
    pending.resolve({ id: 'structure-job-1', status: 'partial', done: 1, total: 2 })
    await flush()
    assert.equal(h.state.isStructuring(h.state.reader), false)
    assert.equal(h.state.readerPageJob.status, 'partial')
    assert.equal(h.state.readerMarkdown, null)
    assert.deepEqual(h.extractionCalls, [41, 41])
    h.state.switchReaderTab('text')
    await flush()
    assert.match(h.state.readerMarkdown.markdown, /结构化扫描正文/)
  } finally { await h.close() }
})

test('review ignores stale rows and reloads only the current report while keeping the queue on the same page', async () => {
  let artifactRevision = 'f'.repeat(64)
  const blocks = Array.from({ length: 42 }, (_, index) => ({
    id: `para-${index + 1}`, type: 'para', quality: 'low_confidence', cleanText: `合成段落 ${index + 1}`,
    indexed: false, rect: [20, 40, 100, 70], page: 2,
  }))
  const report = () => ({ ...syntheticExtraction(), format: 'markdown', artifactRevision,
    pages: [{ page: 2, width: 600, height: 800, coordinateUnit: 'pt', method: 'ocr', blocks: blocks.map(block => ({ ...block })) }],
  })
  const h = await harness({}, { reviewExtractionBlock: (_id, data) => {
    const block = blocks.find(item => item.id === data.blockId)
    Object.assign(block, { quality: 'accepted', cleanText: data.content, indexed: true })
    artifactRevision = '1'.repeat(64)
    return { ...data, artifactRevision, block }
  } })
  try {
    h.setExtractionLoader(async () => report())
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    h.state.blockFilter = 'rejected'
    await flush()
    h.state.blockPage = 2
    const stale = h.state.visibleExtractionRows[0]
    artifactRevision = 'e'.repeat(64)
    await h.state.ensureExtraction(true)
    await h.state.reviewExtractionItem(stale, 'confirm')
    assert.deepEqual(h.writes.filter(call => call.action === 'reviewExtractionBlock'), [])
    h.state.blockPage = 2
    const current = h.state.visibleExtractionRows[0]
    await h.state.reviewExtractionItem(current, 'confirm', { contentType: 'text', content: '合成修正段落' })
    assert.deepEqual(h.writes.filter(call => call.action === 'reviewExtractionBlock'), [{
      action: 'reviewExtractionBlock', id: 41, data: { blockId: 'para-21', page: 2, sourceRevision,
        artifactRevision: 'e'.repeat(64), version: 'published', action: 'confirm', contentType: 'text', content: '合成修正段落' },
    }])
    assert.deepEqual(h.extractionCalls, [41, 41, 41])
    assert.deepEqual(h.markdownCalls, [])
    assert.equal(h.state.blockFilter, 'rejected')
    assert.equal(h.state.blockPage, 2)
    assert.equal(h.state.reviewOperation, null)
    assert.equal(h.state.visibleExtractionRows[0].id, 'para-22')
  } finally { await h.close() }
})

test('completing the last review refreshes only the current library row and retains parser details', async () => {
  const warnings = ['合成版面提示']
  let reviewed = false
  const h = await harness({ folderId: '7' }, { reviewExtractionBlock: () => { reviewed = true } })
  try {
    h.setResult({ list: [
      { id: 41, ext: 'pdf', textStatus: 'ok', textChars: 213, extractionCoverage: { partial: true, completedPages: 2, totalPages: 2 } },
      { id: 42, ext: 'pdf', textStatus: 'ok', textChars: 400 },
    ], total: 43 })
    h.state.onPageChange(2)
    await flush()
    const document = h.state.explorerRows.find(row => row.id === 41)
    const other = h.state.explorerRows.find(row => row.id === 42)
    h.state.onSelectionChange([document, other])
    const pageCount = h.pageCalls.length
    h.setExtractionLoader(async () => {
      const report = syntheticExtraction()
      const block = report.pages[0].blocks[1]
      if (reviewed) Object.assign(block, { indexed: true, quality: 'accepted' })
      return { ...report, artifactRevision: (reviewed ? 'c' : 'b').repeat(64),
        chars: reviewed ? 256 : 213, completedPages: 2,
        report: { ...report.report, partial: !reviewed, rejectedPages: 0, warnings } }
    })
    await h.state.openReader(document)
    h.state.switchReaderTab('extraction')
    await flush()
    assert.equal(h.state.reportNeedsAttention, true)
    assert.equal(h.state.textLabel(document), '部分完成')
    h.state.blockFilter = 'rejected'
    await flush()
    await h.state.reviewExtractionItem(h.state.visibleExtractionRows[0], 'confirm')
    assert.equal(h.state.reportNeedsAttention, false)
    assert.deepEqual(h.state.reportExtraction.report.warnings, warnings)
    const rows = h.state.explorerRows.filter(row => !explorer.isExplorerFolder(row))
    assert.deepEqual(rows.map(h.state.textLabel), ['已收录 256 字', '已收录 400 字'])
    assert.deepEqual(h.state.selectedRows.map(row => row.id), [41, 42])
    assert.equal(h.state.pager.page, 2)
    assert.equal(h.state.selectedFolder, 7)
    assert.equal(h.pageCalls.length, pageCount)
  } finally { await h.close() }
})

test('direct review opens pending formulas and keeps manual version selection separate from published evidence', async () => {
  const revision = 'a'.repeat(64)
  const candidate = { status: 'partial', sourceSha256: revision, pipelineVersion: 'document-ingestion-v5-scan-hq2',
    markdown: '# 合成扫描候选', format: 'markdown', artifactRevision: 'b'.repeat(64), report: { totalPages: 2, partial: true },
    pages: [{ page: 2, width: 600, height: 800, coordinateUnit: 'pt', method: 'ocr', blocks: [
      { id: 'shared-formula', type: 'formula', rect: [20, 40, 100, 70], indexed: false, latexStatus: 'needs_review', latex: 'x+2' },
    ] }] }
  const published = { ...syntheticExtraction(revision), format: 'markdown', artifactRevision: 'c'.repeat(64),
    pendingUpgrade: true, scanCandidate: candidate,
    scanProgress: { completedPages: 1, report: { totalPages: 2, partial: true } },
    pages: [{ page: 1, blocks: [{ id: 'shared-formula', indexed: true, latexStatus: 'recognized', latex: 'x+1', text: '合成已发布正文' }] }] }
  const h = await harness()
  try {
    h.setExtractionLoader(async () => published)
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    assert.equal(h.state.viewingScanCandidate, true)
    assert.equal(h.state.blockFilter, 'rejected')
    assert.deepEqual(h.state.visibleExtractionRows.map(item => [item.id, item.page]), [['shared-formula', 2]])
    assert.deepEqual(h.writes, [])
    assert.match(h.state.renderCandidateMarkdownSection(0).html, /合成扫描候选/)
    assert.equal(h.state.formulaReviewCount, 1)
    const block = h.state.visibleExtractionRows[0]
    await h.state.openExtractionBlock(block)
    assert.deepEqual(h.state.readerLocation.rect, [20, 40, 100, 70])
    assert.equal(h.state.readerLocation.page, 2)
    h.state.switchReaderTab('extraction')
    h.state.selectExtractionReport('published')
    await flush()
    assert.equal(h.state.viewingScanCandidate, false)
    assert.equal(h.state.visibleExtractionRows[0].text, '合成已发布正文')
    h.state.switchReaderTab('doc')
    h.state.switchReaderTab('extraction')
    await flush()
    assert.equal(h.state.viewingScanCandidate, false)
    await h.state.reviewExtractionItem(block, 'confirm', { contentType: 'formula', content: 'x+3' })
    assert.deepEqual(h.writes, [])
    h.state.selectExtractionReport('candidate')
    await flush()
    assert.equal(h.state.blockFilter, 'rejected')
    await h.state.reviewExtractionItem(h.state.visibleExtractionRows[0], 'confirm', { contentType: 'formula', content: 'x+3' })
    assert.deepEqual(h.writes.filter(call => call.action === 'reviewExtractionBlock'), [{
      action: 'reviewExtractionBlock', id: 41, data: { blockId: 'shared-formula', page: 2, sourceRevision: revision,
        artifactRevision: candidate.artifactRevision, version: 'candidate', action: 'confirm', contentType: 'formula', content: 'x+3' },
    }])
    assert.equal(h.state.readerExtraction.pages[0].blocks[0].text, '合成已发布正文')
  } finally { await h.close() }
})

test('direct review shows published pending blocks when the newer scan has no review items', async () => {
  const h = await harness()
  const published = syntheticExtraction()
  const reviewed = versionedMarkdown('candidate', {
    pages: versionedMarkdown('published').pages,
    reviewSummary: { formulaCount: 0, otherCount: 0, total: 0, complete: true },
  })
  try {
    for (const [id, scanCandidate] of [[41, null], [42, reviewed]]) {
      h.setExtractionLoader(async () => ({ ...published, pendingUpgrade: !!scanCandidate, scanCandidate }))
      await h.state.openReader({ id, ext: 'pdf' })
      if (scanCandidate) await h.state.ensureExtraction()
      h.state.switchReaderTab('extraction')
      await flush()
      assert.equal(h.state.viewingScanCandidate, false)
      assert.equal(h.state.blockFilter, 'rejected')
      assert.deepEqual(h.state.visibleExtractionRows.map(item => item.id), ['rejected-1'])
    }
  } finally { await h.close() }
})

test('single-block recognition pins the opened artifact version and never saves the proposed content', async () => {
  const revision = 'a'.repeat(64), artifactRevision = 'b'.repeat(64)
  const candidate = { status: 'partial', sourceSha256: revision, artifactRevision, report: { totalPages: 2 },
    pages: [{ page: 2, width: 600, height: 800, coordinateUnit: 'pt', method: 'ocr', blocks: [
      { id: 'recognize-one', type: 'para', cleanText: '合成旧识别', rect: [20, 40, 100, 70], indexed: false },
      { id: 'missing-crop', type: 'para', cleanText: '合成无坐标内容', indexed: false },
    ] }] }
  const pending = deferred()
  const result = { content: '合成补识别内容', contentType: 'text', method: 'deepseek_ocr' }
  const h = await harness({}, {
    deepSeekOcrCapability: { available: true, official: true },
    recognizeExtractionBlock: () => pending.promise,
  })
  try {
    h.setExtractionLoader(async () => ({ ...syntheticExtraction(revision), pendingUpgrade: true, scanCandidate: candidate }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    h.state.extractionReportMode = 'candidate'
    h.state.blockFilter = 'rejected'
    await flush()
    const [block, missingCrop] = h.state.extractionRows
    await h.state.recognizeExtractionItem(missingCrop, 'deepseek_ocr')
    await h.state.recognizeExtractionItem(block, 'vision')
    const recognizing = h.state.recognizeExtractionItem(block, 'deepseek_ocr')
    await h.state.recognizeExtractionItem(block, 'deepseek_ocr')
    assert.deepEqual(h.writes.filter(call => call.action !== 'text'), [{ action: 'recognizeExtractionBlock', id: 41,
      data: { page: 2, blockId: 'recognize-one', version: 'candidate', method: 'deepseek_ocr',
        sourceRevision: revision, artifactRevision } }])
    pending.resolve(result)
    assert.deepEqual(await recognizing, result)
    assert.equal(h.state.extractionRows[0].cleanText, '合成旧识别')
    assert.equal(h.state.reviewOperation, null)
    assert.deepEqual(h.writes.filter(call => call.action === 'reviewExtractionBlock'), [])
  } finally { await h.close() }
})

test('batch recognition scopes the job to the report, stages only visible results and retains siblings after confirmation', async () => {
  const id = 41, sourceRevision = 'a'.repeat(64), artifactRevision = 'b'.repeat(64)
  const scope = { version: 'published', sourceRevision }
  const pendingBlock = blockId => ({ id: blockId, type: 'para', cleanText: '合成旧识别', rect: [20, 40, 100, 70], indexed: false })
  const blocks = [pendingBlock('invalid\u0000id'), ...Array.from({ length: 22 }, (_, index) => pendingBlock('crop-' + (index + 1)))]
  const page = { page: 2, width: 600, height: 800, coordinateUnit: 'pt', method: 'ocr', blocks }
  let report = { status: 'ok', sourceSha256: sourceRevision, artifactRevision, pages: [page] }
  let job = null
  const h = await harness({}, {
    deepSeekOcrCapability: { available: true, official: true },
    blockRecognitionJob: () => job,
    startBlockRecognitionJob: () => (job = { id: 'synthetic-job', status: 'running', done: 0, total: 23, ready: 0, failed: 0, skipped: 1, method: 'deepseek_ocr' }),
    stopBlockRecognitionJob: () => (job = { ...job, status: 'stopping', done: 21, ready: 21 }),
    blockRecognitionResults: (_id, data) => job?.ready ? data.blocks.map(block => ({
      ...block, preview: { content: '合成新结果 ' + block.blockId, contentType: 'text', method: job.method },
    })) : [],
    reviewExtractionBlock: (_id, data) => {
      blocks.find(block => block.id === data.blockId).indexed = true
      report = { ...report, artifactRevision: 'c'.repeat(64) }
      return { ...data, artifactRevision: report.artifactRevision }
    },
  })
  try {
    h.setExtractionLoader(async () => report)
    await h.state.openReader({ id, ext: 'pdf' })
    assert.deepEqual(h.recognitionJobCalls, [])
    h.state.switchReaderTab('extraction')
    await flush()
    assert.deepEqual(h.recognitionJobCalls.at(-1), { id, params: scope })
    await h.state.toggleBatchOptions()
    await h.state.controlBatchRecognition('start')
    h.state.batchMethod = 'vision'
    await h.state.controlBatchRecognition('start')
    assert.deepEqual(h.writes.filter(call => call.action !== 'text'), [])
    h.state.batchMethod = 'deepseek_ocr'
    await h.state.controlBatchRecognition('start')
    await flush()
    assert.equal(h.state.blockFilter, 'rejected')
    assert.equal(h.state.reviewBlocksDisabled, true)
    await h.state.controlBatchRecognition('stop')
    assert.equal(h.state.batchJob.status, 'stopping')
    job = { ...job, status: 'stopped' }
    ++h.state.batchStatusRefresh
    await flush()
    assert.equal(h.state.reviewBlocksDisabled, false)
    assert.deepEqual(h.writes.filter(call => call.action !== 'text'), [
      { action: 'startBlockRecognitionJob', id, data: { ...scope, artifactRevision, method: 'deepseek_ocr' } },
      { action: 'stopBlockRecognitionJob', id, data: scope },
    ])
    assert.equal(h.recognitionResultCalls.at(-1).data.blocks.length, 19)
    assert.ok(h.recognitionResultCalls.every(call => call.data.blocks.length <= 20
      && call.data.blocks.every(block => !block.blockId.startsWith('invalid'))))
    await h.state.changeExtractionPage(2)
    await flush()
    assert.deepEqual(h.recognitionResultCalls.at(-1).data.blocks.map(block => block.blockId), ['crop-20', 'crop-21', 'crop-22'])
    assert.equal(h.state.batchResults.get('2:crop-20').preview.content, '合成新结果 crop-20')
    await h.state.reviewExtractionItem(h.state.visibleExtractionRows[0], 'confirm', { contentType: 'text', content: '修正后的合成识别' })
    await flush()
    assert.equal(h.recognitionResultCalls.at(-1).data.artifactRevision, report.artifactRevision)
    assert.equal(h.state.batchResults.has('2:crop-20'), false)
    assert.equal(h.state.batchResults.get('2:crop-21').preview.content, '合成新结果 crop-21')
    assert.equal(h.writes.filter(call => call.action === 'reviewExtractionBlock').length, 1)
    await h.state.openReader({ id: 42, ext: 'pdf' })
    assert.equal(h.state.batchJob, null)
    assert.equal(h.state.batchResults.size, 0)
  } finally { await h.close() }
})

test('batch formula confirmation refreshes the candidate report and keeps the current page and unmatched drafts', async () => {
  const id = 41, sourceRevision = 'a'.repeat(64), artifactRevision = 'b'.repeat(64)
  const resultingArtifactRevision = 'e'.repeat(64)
  const originalFormula = { id: 'same-formula', type: 'formula', latexStatus: 'needs_review', latex: 'x+2',
    rect: [20, 40, 100, 70], indexed: false }
  const pending = Array.from({ length: 22 }, (_, index) => ({ id: 'pending-' + (index + 1), type: 'para',
    cleanText: '合成待核对段落', rect: [20, 100, 100, 120], indexed: false }))
  const page = { page: 2, width: 600, height: 800, coordinateUnit: 'pt', blocks: [originalFormula, ...pending] }
  const candidate = versionedMarkdown('candidate', { sourceSha256: sourceRevision, artifactRevision, pages: [page] })
  const initial = { ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: candidate }
  const saved = { ...initial, scanCandidate: { ...candidate, artifactRevision: resultingArtifactRevision,
    pages: [{ ...page, blocks: [{ ...originalFormula, indexed: true, latexStatus: 'recognized' }, ...pending] }] } }
  const jobScope = { id: 'formula-job', version: 'candidate', status: 'running', sourceRevision, artifactRevision,
    method: 'deepseek_ocr', done: 0, ready: 0, failed: 0, skipped: 0, confirmed: 0, total: 23 }
  const refresh = deferred()
  let result = initial, job = jobScope
  const h = await harness({}, {
    blockRecognitionJob: (_, scope) => scope.version === 'candidate' ? job : null,
    blockRecognitionResults: (_, data) => data.blocks.map(block => ({
      ...block, preview: { contentType: 'text', content: '合成新结果 ' + block.blockId, method: job.method },
    })),
  })
  try {
    h.setExtractionLoader(() => result)
    await h.state.openReader({ id, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    assert.equal(h.state.reviewVersion, 'candidate')
    assert.equal(h.state.blockFilter, 'rejected')
    assert.equal(h.state.formulaReviewCount, 1)
    await h.state.changeExtractionPage(2)
    job = { ...jobScope, status: 'finalizing', done: 23, ready: 23 }
    ++h.state.batchStatusRefresh
    await flush()
    assert.equal(h.state.reviewBlocksDisabled, true)
    assert.equal(h.state.batchCanStop, false)
    await h.state.controlBatchRecognition('stop')
    assert.equal(h.writes.length, 0)
    result = refresh.promise
    job = { ...job, status: 'completed', ready: 22, confirmed: 1, resultingArtifactRevision }
    ++h.state.batchStatusRefresh
    await flush()
    assert.equal(h.state.batchReportRefreshing, true)
    assert.equal(h.state.reviewBlocksDisabled, true)
    assert.deepEqual(h.extractionCalls, [id, id])
    refresh.resolve(saved)
    await flush()
    assert.equal(h.state.batchJob.confirmed, 1)
    assert.equal(h.state.batchJob.ready, 22)
    assert.equal(h.state.batchReportRefreshing, false)
    assert.equal(h.state.reviewBlocksDisabled, false)
    assert.equal(h.state.reviewVersion, 'candidate')
    assert.equal(h.state.formulaReviewCount, 0)
    assert.equal(h.state.blockPage, 2)
    assert.equal(h.recognitionResultCalls.at(-1).data.artifactRevision, resultingArtifactRevision)
    assert.deepEqual(h.recognitionResultCalls.at(-1).data.blocks.map(block => block.blockId), ['pending-21', 'pending-22'])
    assert.equal(h.state.batchResults.get('2:pending-21').preview.content, '合成新结果 pending-21')
    ++h.state.batchStatusRefresh
    await flush()
    assert.deepEqual(h.extractionCalls, [id, id], 'repeated terminal polls do not reload the report')
    assert.equal(h.writes.length, 0)
    assert.match(source, /返回公式且两次 LaTeX 一致并通过校验时，会自动确认/)
    assert.match(source, /自动确认 {{ batchJob\.confirmed }} 块/)
    assert.match(source, /生成待核对结果 {{ batchJob\.ready }} 块/)
  } finally { await h.close() }
})

test('cloud formula review starts from the wanted revision and leaves unmatched formulas and earlier drafts visible', async () => {
  const id = 41, sourceRevision = 'a'.repeat(64), artifactRevision = 'b'.repeat(64), resultingArtifactRevision = 'd'.repeat(64)
  const candidate = versionedMarkdown('candidate')
  const page = candidate.pages[0]
  const originalFormula = page.blocks[0]
  const alternativeFormula = { ...originalFormula, id: 'different', latex: 'x-2', rect: [10, 45, 60, 65] }
  const unlocatedFormula = { ...originalFormula, id: 'unlocated', rect: null }
  const ambiguousFormula = { ...originalFormula, id: 'ambiguous', latex: 'x?', rect: [10, 71, 60, 90] }
  const earlierDraft = { id: 'paragraph', type: 'para', quality: 'low_confidence', indexed: false, rect: [10, 100, 60, 120] }
  const blocks = [originalFormula, alternativeFormula, unlocatedFormula, ambiguousFormula, earlierDraft]
  const initial = { ...versionedMarkdown('published'), pendingUpgrade: true,
    scanCandidate: { ...candidate, pages: [{ ...page, blocks }] } }
  const saved = { ...initial, scanCandidate: { ...initial.scanCandidate, artifactRevision: resultingArtifactRevision,
    pages: [{ ...page, blocks: [{ ...originalFormula, indexed: true, quality: 'accepted', latexStatus: 'recognized',
      latexMessage: '已由云端模型对照原图核对' }, ...blocks.slice(1)] }] } }
  let report = initial, job = null
  const start = deferred()
  const jobScope = { id: 'formula-cloud-job', sourceRevision, artifactRevision, version: 'candidate',
    method: 'cloud_formula_review', done: 0, ready: 0, held: 0, confirmed: 0, failed: 0, skipped: 2, total: 4 }
  const h = await harness({}, {
    cloudFormulaCapability: { available: true, profile: '合成服务', model: '合成视觉模型' },
    blockRecognitionJob: (_, scope) => scope.version === 'candidate' ? job : null,
    startCloudFormulaReviewJob: () => start.promise,
    blockRecognitionResults: (_, data) => [
      ...(job?.held ? [{ page: 2, blockId: 'different', error: '公式存在差异，请对照原图。' }] : []),
      ...(data.blocks.some(block => block.blockId === 'paragraph') ? [{ page: 2, blockId: 'paragraph',
        preview: { content: '先前的合成识别草稿', method: 'deepseek_ocr', contentType: 'text' } }] : []),
    ],
  })
  try {
    h.setExtractionLoader(() => report)
    await h.state.openReader({ id, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    assert.equal(h.state.cloudFormulaTarget, '合成服务 / 合成视觉模型')
    assert.equal(h.state.cloudFormulaEligibleCount, 2)
    assert.equal(h.state.canStartCloudFormulaReview, true)
    assert.deepEqual(h.writes, [], 'opening a report never starts cloud review')
    const requested = h.state.controlBatchRecognition('cloud-formula-review')
    assert.equal(h.state.canStartCloudFormulaReview, false)
    await h.state.controlBatchRecognition('cloud-formula-review')
    assert.deepEqual(h.writes, [{ action: 'startCloudFormulaReviewJob', id,
      data: { version: 'candidate', sourceRevision, artifactRevision } }])
    job = { ...jobScope, status: 'running' }
    start.resolve(job)
    await requested
    await flush()
    assert.equal(h.state.cloudFormulaJob, true)
    assert.equal(h.state.batchStatusLabel, '正在核对公式')
    assert.equal(h.state.blockFilter, 'rejected')
    assert.equal(h.state.reviewBlocksDisabled, true)
    report = saved
    job = { ...jobScope, status: 'completed', done: 2, held: 1, confirmed: 1, resultingArtifactRevision }
    ++h.state.batchStatusRefresh
    await flush()
    assert.equal(h.state.batchStatusLabel, '公式核对完成')
    assert.equal(h.state.batchJob.held, 1)
    assert.equal(h.state.reviewBlocksDisabled, false)
    assert.equal(h.state.reviewVersion, 'candidate')
    assert.equal(h.state.reportExtraction.artifactRevision, resultingArtifactRevision)
    assert.ok(!h.state.visibleExtractionRows.some(block => block.id === originalFormula.id))
    assert.equal(h.state.batchResults.get('2:different').error, '公式存在差异，请对照原图。')
    assert.equal(h.state.batchResults.get('2:paragraph').preview.content, '先前的合成识别草稿')
    assert.equal(h.writes.length, 1)
    assert.match(source, /aria-describedby="file-cloud-formula-review-hint"/)
    assert.match(source, /原文裁图和现有 LaTeX 发给/)
  } finally { await h.close() }
})

test('single-formula cloud review sends only the visible target with its report revision', async () => {
  const candidate = versionedMarkdown('candidate')
  const h = await harness({}, {
    cloudFormulaCapability: { available: true, profile: '合成服务' },
    startCloudFormulaReviewJob: () => null,
  })
  try {
    h.setExtractionLoader(() => ({ ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: candidate }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    const formula = h.state.visibleExtractionRows.find(block => block.type === 'formula')
    assert.ok(formula)
    await h.state.controlBatchRecognition('cloud-formula-review', { ...formula, id: 'invisible' })
    assert.deepEqual(h.writes, [])
    await h.state.controlBatchRecognition('cloud-formula-review', formula)
    assert.deepEqual(h.writes, [{ action: 'startCloudFormulaReviewJob', id: 41, data: {
      version: 'candidate', sourceRevision: candidate.sourceSha256, artifactRevision: candidate.artifactRevision,
      page: formula.page, blockId: formula.id,
    } }])
  } finally { await h.close() }
})

test('unconfigured cloud formula review remains disabled even with a reviewable formula', async () => {
  const h = await harness({}, { cloudFormulaCapability: { available: false, reason: '请配置合成云端模型' } })
  try {
    h.setExtractionLoader(() => ({ ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: versionedMarkdown() }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    assert.equal(h.state.cloudFormulaEligibleCount, 1)
    assert.equal(h.state.canStartCloudFormulaReview, false)
    await h.state.controlBatchRecognition('cloud-formula-review')
    assert.deepEqual(h.writes, [])
  } finally { await h.close() }
})

test('automatic cloud formula review for a new scan tracks the exact candidate even when published is selected', async () => {
  const id = 41
  const published = versionedMarkdown('published')
  const candidate = versionedMarkdown('candidate', { report: { totalPages: 2, completedPages: 2 } })
  const page = candidate.pages[0], [matched] = page.blocks
  const held = { ...matched, id: 'held', latex: 'x-2' }
  candidate.pages = [{ ...page, blocks: [matched, held] }]
  const sourceRevision = candidate.sourceSha256, artifactRevision = candidate.artifactRevision
  const resultingArtifactRevision = 'e'.repeat(64)
  const scope = { version: 'candidate', sourceRevision }
  const pendingScan = deferred()
  let report = published
  let formulaReview = { id: 'scan-formula-job', ...scope, artifactRevision, method: 'cloud_formula_review',
    status: 'running', done: 0, total: 2, ready: 0, held: 0, failed: 0, skipped: 0, confirmed: 0 }
  const h = await harness({}, {
    structureCapability: { configured: true, available: true },
    cloudFormulaCapability: { available: true, profile: '合成云端', model: '合成视觉模型' },
    structureLoader: () => pendingScan.promise,
    blockRecognitionJob: (_, query) => query.version === scope.version ? formulaReview : null,
    blockRecognitionResults: (_, data) => data.artifactRevision === resultingArtifactRevision
      ? [{ page: 2, blockId: 'held', error: '合成公式仍待核对' }] : [],
  })
  try {
    h.setExtractionLoader(() => report)
    await h.state.openReader({ id, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    assert.equal(h.state.reviewVersion, 'published')
    assert.match(h.state.automaticFormulaReviewHelp, /扫描完成后.*原文裁图和现有 LaTeX 发给 合成云端 \/ 合成视觉模型.*自动核对一次/)
    await h.state.processReaderStructure()
    report = { ...published, pendingUpgrade: true, scanCandidate: candidate }
    pendingScan.resolve({ id: 'structure-job-1', status: 'partial', pendingUpgrade: true, formulaReview: { ...formulaReview, status: 'queued' } })
    await flush()
    assert.equal(h.state.reviewVersion, 'published')
    assert.equal(h.state.automaticFormulaJob.status, 'running')
    assert.equal(h.state.showAutomaticFormulaProgress, true)
    assert.equal(h.state.batchJob, null)
    assert.equal(h.state.batchReviewBusyFor(h.state.reader), true)
    assert.ok(h.recognitionJobCalls.some(call => call.id === id && call.params.version === scope.version
      && call.params.sourceRevision === sourceRevision))

    formulaReview = { ...formulaReview, status: 'completed', done: 2, confirmed: 1, held: 1, resultingArtifactRevision }
    report = { ...report, scanCandidate: { ...candidate, artifactRevision: resultingArtifactRevision,
      pages: [{ ...page, blocks: [{ ...matched, latexStatus: 'recognized', indexed: true, quality: 'accepted' }, held] }] } }
    ++h.state.batchStatusRefresh
    await flush()
    assert.equal(h.state.automaticFormulaJob.status, 'completed')
    assert.equal(h.state.reportExtraction.artifactRevision, published.artifactRevision)
    assert.equal(h.state.reviewVersion, 'published')
    await h.state.openAutomaticFormulaReview()
    await flush()
    assert.equal(h.state.showAutomaticFormulaProgress, false)
    assert.equal(h.state.reviewVersion, 'candidate')
    assert.equal(h.state.reportExtraction.artifactRevision, resultingArtifactRevision)
    assert.equal(h.state.batchResults.get('2:held').error, '合成公式仍待核对')
    assert.deepEqual(h.writes, [{ action: 'processStructure', id: '41', resume: false }])
  } finally { await h.close() }
})

test('formula confirmation refresh leaves a subsequently selected report untouched', async () => {
  const id = 41, sourceRevision = 'a'.repeat(64), artifactRevision = 'b'.repeat(64), resultingArtifactRevision = 'e'.repeat(64)
  const candidate = versionedMarkdown('candidate', { artifactRevision })
  const initial = { ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: candidate }
  const refresh = deferred()
  let result = initial, job = { id: 'late-formula-job', version: 'candidate', status: 'running', done: 0, ready: 0,
    failed: 0, skipped: 0, confirmed: 0, total: 1, method: 'deepseek_ocr', sourceRevision, artifactRevision }
  const h = await harness({}, { blockRecognitionJob: (_, scope) => scope.version === 'candidate' ? job : null })
  try {
    h.setExtractionLoader(() => result)
    await h.state.openReader({ id, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    assert.equal(h.state.reviewVersion, 'candidate')
    result = refresh.promise
    job = { ...job, status: 'completed', done: 1, confirmed: 1, resultingArtifactRevision }
    ++h.state.batchStatusRefresh
    await flush()
    assert.equal(h.state.batchReportRefreshing, true)
    h.state.selectExtractionReport('published')
    await flush()
    refresh.resolve({ ...initial, scanCandidate: { ...candidate, artifactRevision: resultingArtifactRevision } })
    await flush()
    assert.equal(h.state.batchReportRefreshing, false)
    assert.equal(h.state.reviewVersion, 'published')
    assert.equal(h.state.readerExtraction.scanCandidate.artifactRevision, artifactRevision)
    assert.equal(h.state.reviewReloadRequired, false)
    assert.equal(h.writes.length, 0)
  } finally { await h.close() }
})

test('a persisted review with a failed report reload does not allow a second write from stale evidence', async () => {
  let report = { ...syntheticExtraction(), format: 'markdown', artifactRevision: 'b'.repeat(64) }
  let loadFailed = false
  const h = await harness({}, { reviewExtractionBlock: (_id, data) => {
    loadFailed = true
    report = { ...report, artifactRevision: 'e'.repeat(64) }
    return { ...data, artifactRevision: report.artifactRevision, block: { id: data.blockId, quality: 'review_excluded', indexed: false } }
  } })
  try {
    h.setExtractionLoader(async () => {
      if (loadFailed) throw new Error('合成报告读取错误')
      return report
    })
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    h.state.blockFilter = 'rejected'
    await flush()
    const stale = h.state.visibleExtractionRows[0]
    await h.state.reviewExtractionItem(stale, 'exclude')
    assert.equal(h.state.reviewReloadRequired, true)
    await h.state.reviewExtractionItem(stale, 'exclude')
    assert.equal(h.writes.filter(call => call.action === 'reviewExtractionBlock').length, 1)
    assert.equal(h.state.reviewOperation, null)
    loadFailed = false
    await h.state.reloadReviewReport()
    assert.equal(h.state.reviewReloadRequired, false)
    assert.equal(h.state.readerExtraction.artifactRevision, report.artifactRevision)
  } finally { await h.close() }
})

test('migration starts only on demand and a second click cannot create a duplicate background task', async () => {
  const h = await harness()
  try {
    assert.equal(h.writes.some(call => call.action === 'migrateMarkdown'), false)
    const pending = deferred()
    h.setMigrationLoader(() => pending.promise)
    await h.state.startMarkdownMigration()
    await h.state.startMarkdownMigration()
    assert.equal(h.writes.filter(call => call.action === 'migrateMarkdown').length, 1)
    assert.equal(h.state.migrationBusy, true)
    pending.resolve({ id: 'migration-job-1', status: 'completed', done: 2, total: 2, failed: 0 })
    await flush()
    assert.equal(h.state.migrationJob.status, 'completed')
    assert.equal(h.state.migrationBusy, false)
  } finally { await h.close() }
})

test('continuing media processing never forces already reliable regions to be recognized again', async () => {
  const h = await harness()
  try {
    h.setExtractionLoader(async () => ({ ...syntheticExtraction(), pages: [{ page: 1, blocks: [
      { id: 'reliable-formula', type: 'formula', quality: 'recognized', latexStatus: 'recognized', indexed: true, latex: 'x_1' },
      { id: 'pending-region-13', type: 'figure', quality: 'pending', indexed: false },
    ] }] }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    assert.equal(h.state.mediaPreviouslyProcessed, true)
    await h.state.processReaderMedia()
    assert.deepEqual(h.writes.filter(call => call.action === 'processMedia'), [{ action: 'processMedia', id: 41, force: false }])
  } finally { await h.close() }
})

const linkedMediaId = '11111111-1111-4111-8111-111111111111'
const linkedMigrationId = '22222222-2222-4222-8222-222222222222'

test('existing media and migration deep links only GET their jobs and never create processing tasks', async () => {
  const h = await harness({ read: '41', mediaJob: linkedMediaId, migrationJob: linkedMigrationId })
  try {
    assert.deepEqual(h.mediaJobCalls, [linkedMediaId])
    assert.deepEqual(h.migrationJobCalls, [linkedMigrationId])
    assert.equal(h.state.mediaJob.fileId, '41')
    assert.equal(h.state.readerTab, 'text')
    assert.equal(h.writes.some(call => ['processMedia', 'migrateMarkdown'].includes(call.action)), false)
  } finally { await h.close() }
  const migrationOnly = await harness({ migrationJob: linkedMigrationId })
  try {
    assert.deepEqual(migrationOnly.mediaJobCalls, [])
    assert.deepEqual(migrationOnly.migrationJobCalls, [linkedMigrationId])
    assert.equal(migrationOnly.state.reader, null)
  } finally { await migrationOnly.close() }
})

test('invalid job links are ignored without GET or POST processing requests', async () => {
  for (const query of [{ read: '41', mediaJob: 'bad', migrationJob: 'bad' }, { read: '0', mediaJob: linkedMediaId },
    { mediaJob: linkedMediaId }, { read: ['41'], mediaJob: linkedMediaId }, { read: '41', mediaJob: [linkedMediaId], migrationJob: [linkedMigrationId] }]) {
    const h = await harness(query)
    try {
      assert.deepEqual(h.mediaJobCalls, [])
      assert.deepEqual(h.migrationJobCalls, [])
      assert.equal(h.writes.some(call => ['processMedia', 'migrateMarkdown'].includes(call.action)), false)
    } finally { await h.close() }
  }
})

test('route jobs take precedence per kind over local storage without duplicate polling', async () => {
  const previous = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  const values = new Map(), storage = { getItem: key => values.get(key), setItem: (key, value) => values.set(key, value) }
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: storage })
  extractionTasks.rememberExtractionTask('media', { id: 'stored-media', fileId: '7', status: 'queued' }, storage)
  extractionTasks.rememberExtractionTask('migration', { id: 'stored-migration', status: 'queued' }, storage)
  extractionTasks.rememberExtractionTask('structure', { id: 'stored-structure', fileId: '41', status: 'queued' }, storage)
  const h = await harness({ read: '41', mediaJob: linkedMediaId })
  try {
    assert.deepEqual(h.mediaJobCalls, [linkedMediaId])
    assert.deepEqual(h.migrationJobCalls, ['stored-migration'])
    assert.deepEqual(h.structureJobCalls, ['stored-structure'])
    assert.equal(h.writes.some(call => call.action === 'processStructure'), false)
  } finally {
    await h.close()
    if (previous) Object.defineProperty(globalThis, 'localStorage', previous)
    else delete globalThis.localStorage
  }
})

test('changing or removing linked job queries invalidates older status results before any refresh', async () => {
  const old = deferred(), removed = deferred()
  const h = await harness({ read: '41', mediaJob: linkedMediaId }, {
    mediaLoader: id => id === linkedMediaId ? old.promise : id === linkedMigrationId ? removed.promise : Promise.resolve({ id, status: 'completed' }),
  })
  try {
    const latestId = '33333333-3333-4333-8333-333333333333'
    h.route.query = { read: '42', mediaJob: latestId }
    await flush()
    assert.equal(h.state.mediaJob.id, latestId)
    assert.equal(h.state.mediaJob.fileId, '42')
    const count = h.markdownCalls.length
    old.resolve({ id: linkedMediaId, status: 'completed' })
    await flush()
    assert.equal(h.state.mediaJob.id, latestId)
    assert.equal(h.markdownCalls.length, count)
    h.route.query = { read: '42', mediaJob: linkedMigrationId }
    await flush()
    h.route.query = { read: '42', mediaJob: 'invalid' }
    await flush()
    const afterRemoval = h.markdownCalls.length
    removed.resolve({ id: linkedMigrationId, status: 'completed' })
    await flush()
    assert.equal(h.state.mediaJob, null)
    assert.equal(h.markdownCalls.length, afterRemoval)
    assert.equal(h.writes.some(call => ['processMedia', 'migrateMarkdown'].includes(call.action)), false)
  } finally { await h.close() }
})
