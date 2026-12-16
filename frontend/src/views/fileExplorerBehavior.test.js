import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { compileScript, parse } from '@vue/compiler-sfc'
import * as vue from 'vue'
import { renderToString } from 'vue/server-renderer'
import * as explorer from '../utils/folderExplorer.js'
import * as folders from '../utils/folders.js'
import * as kinds from '../utils/documentKind.js'
import * as routeReader from '../utils/sourceRouteReader.js'
import * as extractionView from '../utils/documentExtraction.js'
import * as extractionResultFilter from '../utils/extractionResultFilter.js'
import * as sourceLocation from '../utils/sourceLocation.js'
import * as extractedMarkdown from '../utils/extractedMarkdown.js'
import * as extractedMath from '../utils/extractedMath.js'
import * as extractionTasks from '../utils/extractionTasks.js'
import * as readerMarkdownSections from './readerMarkdownSections.js'
import * as readerMarkdownProgress from './readerMarkdownProgress.js'
import * as readerOutline from './useReaderOutline.js'
import * as originalReadingProgress from '../utils/originalReadingProgress.js'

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
  const recognitionJobCalls = [], recognitionResultCalls = [], bulkChecks = [], cropReads = []
  const messages = []
  let uploadWait = null
  const modules = {
    vue,
    'vue-router': { useRoute: () => route, useRouter: () => ({ async replace(target) { navigation.push(target); route.query = target.query; route.hash = target.hash } }) },
    'element-plus': { ElMessage: { success() {}, error(message) { messages.push(message) } }, ElMessageBox: { confirm: async (...args) => { prompts.push(args); return options.confirm?.(...args) }, prompt: async () => ({ value: '合成示例' }) } },
    '@element-plus/icons-vue': { Close: {} },
    '../utils/folderExplorer': explorer, '../utils/folders': folders, '../utils/documentKind': kinds, '../utils/sourceRouteReader': routeReader,
    '../utils/documentExtraction.js': extractionView, '../utils/sourceLocation.js': sourceLocation,
    '../utils/extractionResultFilter.js': extractionResultFilter,
    '../utils/extractedMath.js': extractedMath,
    '../utils/extractedMarkdown.js': extractedMarkdown, '../utils/extractionTasks.js': extractionTasks,
    './readerMarkdownSections.js': readerMarkdownSections,
    './readerMarkdownProgress.js': readerMarkdownProgress,
    './useReaderOutline.js': readerOutline,
    '../utils/readerPdf.js': {},
    '../utils/originalReadingProgress.js': originalReadingProgress,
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
        async resetScanResults(id, resetRevision) { writes.push({ action: 'resetScanResults', id, resetRevision }); return options.resetScanResults?.(id, resetRevision) },
        async extractionCaps() { return { configured: false, available: !!options.basicOcrAvailable, message: '合成环境未启用 OCR', structure: options.structureCapability, multimodal: options.multimodalCapability, deepseekOcr: options.deepSeekOcrCapability, cloudFormulaReview: options.cloudFormulaCapability } },
        async layout(id) { layoutCalls.push(id); return layoutLoader ? layoutLoader(id) : { status: 'ok', pages: [] } },
        async markdown(id, version, signal) { markdownCalls.push(id); markdownVersionCalls.push({ id, version }); return markdownLoader ? markdownLoader(id, version, signal) : { status: 'ok', format: 'markdown', markdown: '# 合成保存正文', indexedMarkdown: '# 合成保存正文', sourceSha256: 'a'.repeat(64), assets: [] } },
        async downloadMarkdown(id, bundle, selection) { writes.push({ action: 'downloadMarkdown', id, bundle, selection }); return options.downloadMarkdown ? options.downloadMarkdown(id, bundle, selection) : { data: new Blob(['synthetic markdown']) } },
        async publishScan(id, data) { writes.push({ action: 'publishScan', id, data }); return options.publishScan?.(id, data) },
        async retainPublishedFormula(id, data) { writes.push({ action: 'retainPublishedFormula', id, data }); return options.retainPublishedFormula?.(id, data) },
        async resolvePublishedFormula(id, data) { writes.push({ action: 'resolvePublishedFormula', id, data }); return options.resolvePublishedFormula?.(id, data) },
        async resolvePublishedFormulas(id, data) { writes.push({ action: 'resolvePublishedFormulas', id, data }); return { resolved: data.blocks.length } },
        async recognizePublishedFormula(id, data) { writes.push({ action: 'recognizePublishedFormula', id, data }); return options.recognizePublishedFormula?.(id, data) },
        async processMedia(id, force, localScan) { writes.push({ action: 'processMedia', id, force, ...(localScan && { localScan }) }); return { id: 'media-job-1', status: 'queued' } },
        async mediaJob(id) { mediaJobCalls.push(id); return mediaLoader ? mediaLoader(id) : { id, status: 'partial', done: 1, total: 1, failed: 0 } },
        async processStructure(id, { resume }) { writes.push({ action: 'processStructure', id, resume }); return { id: 'structure-job-1', status: 'queued' } },
        async structureJob(id) { structureJobCalls.push(id); return options.structureLoader ? options.structureLoader(id) : { id, status: 'completed' } },
        async reviewExtractionBlock(id, data) { writes.push({ action: 'reviewExtractionBlock', id, data }); return options.reviewExtractionBlock?.(id, data) },
        async confirmExtractionBlocks(id, data, signal) {
          if (data.dryRun) {
            bulkChecks.push({ id, data, signal })
            return options.previewBulk?.(id, data, signal) ?? { ...data, confirmable: data.blocks.length, confirmed: 0, recognized: 0, skipped: [] }
          }
          writes.push({ action: 'confirmExtractionBlocks', id, data })
          return options.confirmBulk?.(id, data)
        },
        async recognizeExtractionBlock(id, data) { writes.push({ action: 'recognizeExtractionBlock', id, data }); return options.recognizeExtractionBlock?.(id, data) },
        async startBlockRecognitionJob(id, data) { writes.push({ action: 'startBlockRecognitionJob', id, data }); return options.startBlockRecognitionJob?.(id, data) },
        async startCloudFormulaReviewJob(id, data) { writes.push({ action: 'startCloudFormulaReviewJob', id, data }); return options.startCloudFormulaReviewJob?.(id, data) },
        async blockRecognitionJob(id, params) { recognitionJobCalls.push({ id, params }); return options.blockRecognitionJob?.(id, params) ?? null },
        async stopBlockRecognitionJob(id, data) { writes.push({ action: 'stopBlockRecognitionJob', id, data }); return options.stopBlockRecognitionJob?.(id, data) },
        async blockRecognitionResults(id, data) {
          recognitionResultCalls.push({ id, data })
          return options.blockRecognitionResults?.(id, data) ?? []
        },
        async migrateMarkdown({ method, fileIds }) { writes.push({ action: 'migrateMarkdown', method, fileIds }); return { id: 'migration-job-1', status: 'queued' } },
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
        async detail(id) { return options.detail?.(id) ?? { id, ext: 'md', originName: '路由示例.md' } },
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
    recognitionJobCalls, recognitionResultCalls, bulkChecks, cropReads,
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
    assert.match(h.state.textHint(media), /本批公式与图片处理达到预算。可在待核对列表中查看/)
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

test('closing a finished cleaning task hides both notices and survives reopening its link', async () => {
  const previous = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  const values = new Map()
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: {
    getItem: key => values.get(key), setItem: (key, value) => values.set(key, value),
  } })
  const draft = { status: 'ok', completedPages: 1, report: { totalPages: 1 }, pages: [] }
  const job = { id: '02020202-0202-4202-8202-020202020202', kind: 'extraction', fileId: '42',
    status: 'partial', method: 'deepseek_ocr', pendingUpgrade: true, scanProgress: draft }
  const paused = { id: 'other-paused', kind: 'structure', fileId: '41', status: 'paused', pausable: true, canResume: true }
  const link = { read: '42', extractionJob: job.id }
  const options = {
    async extractionJobLoader() { return job },
    async structureLoader() { return paused },
    async activeCleaningJobs() { return [paused] },
  }
  let h
  try {
    h = await harness(link, options)
    h.setExtractionLoader(async () => ({ status: 'ok', pendingUpgrade: true, scanCandidate: draft }))
    await h.state.ensureExtraction(true)
    assert.equal(h.state.showReaderPageJob, true)
    h.state.dismissDocumentTask(job)
    h.state.dismissDocumentTask(paused)
    assert.deepEqual(h.state.documentJobs.map(task => task.job.id), [paused.id])
    assert.equal(h.state.showReaderPageJob, false)
    assert.equal(h.state.readerPageJob.id, job.id)
    assert.deepEqual(h.state.scanCandidate, draft)
    assert.deepEqual(h.writes, [])
    await h.close()
    h = null

    h = await harness(link, options)
    assert.equal(h.state.readerPageJob.id, job.id)
    assert.equal(h.state.showReaderPageJob, false)
    assert.deepEqual(h.state.documentJobs.map(task => task.job.id), [paused.id])
    await h.state.watchPageJob('extraction', { ...job, id: 'new-cleaning', status: 'failed' })
    assert.equal(h.state.showReaderPageJob, true)
    assert.deepEqual(h.state.documentJobs.map(task => task.job.id), [paused.id, 'new-cleaning'])
  } finally {
    await h?.close()
    if (previous) Object.defineProperty(globalThis, 'localStorage', previous)
    else delete globalThis.localStorage
  }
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

test('table notices stay with their report version, preserve resolved pages, and open the exact original page', async () => {
  const h = await harness()
  const pending = page => `第 ${page} 页表格结构待核对，已保留可用文字与坐标`
  const fixed = page => `第 ${page} 页表格结构已对照原文修正`
  const verified = page => `第 ${page} 页表格结构已对照原文核对`
  const published = { ...syntheticExtraction(), report: { totalPages: 8, warnings: [
    pending(5), fixed(2), pending(5), verified(7), pending(99), '合成通用识别提示',
  ] }, pages: [2, 5, 7].map(page => ({ page, coordinateUnit: 'pt', blocks: [] })) }
  const candidate = { ...published, report: { totalPages: 8, warnings: [verified(8), fixed(8), pending(8)] },
    pages: [{ page: 8, coordinateUnit: 'pt', blocks: [] }] }
  let focused = 0
  try {
    h.setExtractionLoader(async () => ({ ...published, pendingUpgrade: true, scanCandidate: candidate }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    h.state.pdfReader = { focusSource: () => focused++ }
    h.state.selectExtractionReport('published')
    assert.deepEqual(h.state.reportDiagnostics.tablePages.map(({ page, label }) => [page, label]), [
      [2, '已修正'], [5, '待核对'], [7, '已核对'],
    ])
    assert.equal(h.state.reportDiagnostics.pendingTablePages, 1)
    assert.equal(h.state.pendingExtractionRows.length, 0)
    assert.deepEqual(h.state.reportDiagnostics.warnings, [pending(99), '合成通用识别提示'])

    await h.state.openOriginalPage(h.state.reportDiagnostics.tablePages[2].page)
    assert.equal(h.state.readerTab, 'doc')
    assert.deepEqual(h.state.readerLocation, { page: 7, rect: null })
    assert.equal(focused, 1)

    h.state.switchReaderTab('extraction')
    h.state.selectExtractionReport('candidate')
    assert.deepEqual(h.state.reportDiagnostics.tablePages.map(({ page, label }) => [page, label]), [[8, '待核对']])
    assert.deepEqual(h.state.reportDiagnostics.warnings, [])
    assert.deepEqual(h.writes, [])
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

async function renderReportHelp(state) {
  const heading = source.match(/<div class="extraction-block-title">[\s\S]*?<\/div>/)?.[0]
  assert.ok(heading?.includes('<ImageReviewHelp'), 'the report heading owns the shared control')
  assert.equal(source.match(/<ImageReviewHelp\b/g)?.length, 1, 'the control appears once per report')
  const renderHeading = vue.compile(heading)
  const helpSource = readFileSync(new URL('../components/ImageReviewHelp.vue', import.meta.url), 'utf8')
  const help = compileScript(parse(helpSource).descriptor, { id: 'report-help-test', inlineTemplate: true })
  const makeHelp = new Function('modules', help.content.replace(imports,
    (_, names, from) => `const ${names.replace(/\bas\b/g, ':')} = modules[${JSON.stringify(from)}]`).replace('export default', 'return'))
  const app = vue.createSSRApp({ setup: () => () => renderHeading(state, []) })
  app.component('ImageReviewHelp', makeHelp({ vue, '@element-plus/icons-vue': { QuestionFilled: () => null } }))
  app.component('ElTooltip', { inheritAttrs: false, setup: (_, { slots }) => () => [slots.default(), slots.content()] })
  app.component('ElIcon', { inheritAttrs: false, setup: (_, { slots }) => () => slots.default() })
  return renderToString(app)
}

test('one report help control stays available for draft and published formulas without image OCR', async () => {
  const draft = versionedMarkdown()
  const published = versionedMarkdown('published', { pages: [{ ...draft.pages[0], blocks: [
    { id: 'reviewed-formula', type: 'formula', latex: 'x^2', quality: 'accepted', indexed: true },
  ] }] })
  const h = await harness()
  try {
    h.setExtractionLoader(() => ({ ...published, pendingUpgrade: true, scanCandidate: draft }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    for (const version of ['candidate', 'published']) {
      h.state.selectExtractionReport(version)
      await flush()
      const html = await renderReportHelp(h.state)
      assert.equal((html.match(/aria-label="结构化内容块核对说明"/g) || []).length, 1, version)
      assert.match(html, /公式核对/)
      assert.match(html, /截图/)
      assert.doesNotMatch(html, /图片文字与代码|采用当前公式/)
    }
    const comparisonOnly = { ...draft, pages: versionedMarkdown('published').pages, retrievalReview: {
      ...draft.retrievalReview, publishedArtifactRevision: published.artifactRevision,
      unpreservedFormulas: [{ page: 2, blockId: 'reviewed-formula', latex: 'x^2' }],
    } }
    h.setExtractionLoader(() => ({ ...published, pendingUpgrade: true, scanCandidate: comparisonOnly }))
    await h.state.ensureExtraction(true)
    h.state.selectExtractionReport('candidate')
    h.state.resultFilters = { ...h.state.resultFilters, keyword: '没有匹配的合成内容' }
    await flush()
    assert.equal(h.state.visibleExtractionRows.length, 0)
    const comparison = await renderReportHelp(h.state)
    assert.match(comparison, /公式核对/)
    assert.match(comparison, /采用当前公式/)
    assert.match(comparison, /沿用已发布公式/)
    assert.doesNotMatch(comparison, /图片文字与代码/)
    h.setExtractionLoader(() => versionedMarkdown('published'))
    await h.state.ensureExtraction(true)
    const textOnly = await renderReportHelp(h.state)
    assert.match(textOnly, /aria-label="结构化内容块核对说明"/)
    assert.doesNotMatch(textOnly, /公式核对|采用当前公式|图片文字与代码/)
  } finally { await h.close() }
})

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
    let oldSignal
    h.setMarkdownLoader((_, version, signal) => {
      if (version === 'published') return Promise.resolve(versionedMarkdown('published'))
      oldSignal = signal
      return old.promise
    })
    await h.state.openReader({ id: 41, ext: 'pdf' })
    const pending = h.state.ensureMarkdown()
    await h.state.selectMarkdownVersion('published')
    assert.equal(oldSignal.aborted, true)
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
    const candidate = { ...readyForPublication(), markdown: body(), pages, report: { totalPages: 18 } }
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
    await h.state.openReader(row)
    await flush()
    assert.equal(h.state.readerTab, 'text')
    assert.equal(h.state.originalOpened, false)
    assert.equal(h.state.showMarkdownPreview, true)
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

    await h.state.selectMarkdownVersion('candidate')
    capture(hiddenPosition)
    published = { ...candidate, selectedVersion: 'published', retrievalReview: { required: false } }
    await h.state.publishReviewedScan()
    assert.deepEqual(h.state.initialMarkdownPosition, hiddenPosition)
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

test('review shortcuts address the same occurrence in the original EPUB and the published Markdown', async () => {
  const src = 'assets/' + 'd'.repeat(64) + '.png'
  const pages = Array.from({ length: 10 }, (_, i) => ({ page: i + 1, coordinateUnit: 'chapter', blocks: [] }))
  for (const id of ['p9-b1', 'p9-b2']) {
    pages[8].blocks.push({ id, type: 'figure', src, presentation: { sourceRef: 'epub:shared.png' } },
      { id: id + '-local-scan', type: 'code', quality: 'local_scan_review', src })
  }
  const markdown = pages.map(p => `<a id="source-page-${p.page}"></a>\n\n###### 原文第 ${p.page} 节\n\n合成正文`).join('\n\n')
  const saved = versionedMarkdown('published', { pages, markdown, report: { totalPages: 10 } })
  const h = await harness()
  try {
    h.setExtractionLoader(async () => saved)
    h.setMarkdownLoader(async () => saved)
    await h.state.openReader({ id: 41, ext: 'epub' })
    h.state.switchReaderTab('extraction')
    await flush()
    const block = h.state.extractionRows.find(item => item.id === 'p9-b2-local-scan')
    await h.state.openReviewSource(block)
    assert.equal(h.state.readerTab, 'doc')
    assert.equal(h.state.readerLocation.page, 9)
    assert.equal(h.state.readerLocation.blockId, block.id)
    assert.equal(h.state.readerLocation.epubImageRef, 'epub:shared.png')
    h.state.switchReaderTab('extraction')
    const jumps = []
    h.state.markdownPreview = { jumpToReviewBlock(index, location) { jumps.push([index, location]); return 'block' } }
    await h.state.openReviewMarkdown(block)
    assert.equal(h.state.readerTab, 'text')
    assert.equal(h.state.markdownMode, 'preview')
    assert.deepEqual(h.markdownVersionCalls.at(-1), { id: 41, version: 'published' })
    assert.deepEqual(jumps, [[1, { page: 9, blockId: block.id, sourceRevision: saved.sourceSha256, artifactRevision: saved.artifactRevision }]])
    assert.equal(h.writes.length, 0)
  } finally { await h.close() }
})

test('a changed Markdown revision or a newer navigation cannot redirect a review click', async () => {
  const report = versionedMarkdown()
  const h = await harness()
  try {
    h.setExtractionLoader(async () => ({ ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: report }))
    h.setMarkdownLoader(async () => ({ ...report, artifactRevision: 'f'.repeat(64) }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    const block = h.state.extractionRows[0]
    await h.state.openReviewMarkdown(block)
    assert.equal(h.state.readerTab, 'extraction')
    assert.match(h.messages.at(-1), /重新加载报告/)
    const wait = deferred()
    h.setMarkdownLoader(() => wait.promise)
    const opening = h.state.openReviewMarkdown(block)
    h.state.switchReaderTab('doc')
    wait.resolve(report)
    await opening
    assert.equal(h.state.readerTab, 'doc')
    assert.equal(h.writes.length, 0)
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

test('pending Word image text uses its stored original and resolves through the existing review flow', async () => {
  const hash = 'd'.repeat(64), src = `assets/${hash}.png`
  const marker = {
    id: 'synthetic-figure-local-scan', page: 1, type: 'para', quality: 'accepted', indexed: true,
    cleanText: '已收录的合成图片文字', src, presentation: { sourceRef: `local-scan:high-quality-v2:${src}` },
    latexMessage: '本地高精度扫描：high-quality-v2；结果：needs_review；合格块：1；待核对块：1；尝试次数：1',
  }
  const artifact = versionedMarkdown('published', {
    assets: [{ name: src, sha256: hash, bytes: 68, mediaType: 'image/png' }],
    pages: [{ page: 1, coordinateUnit: 'none', method: 'text', blocks: [
      { id: 'synthetic-figure', page: 1, type: 'figure', quality: 'pending', indexed: false, src }, marker,
    ] }],
  })
  const h = await harness({}, { reviewExtractionBlock: () => {
    marker.latexMessage += '；已保留原图与已收录文字'
    artifact.artifactRevision = 'e'.repeat(64)
  } })
  try {
    h.setExtractionLoader(async () => structuredClone(artifact))
    await h.state.openReader({ id: 41, ext: 'docx' })
    h.state.switchReaderTab('extraction')
    await h.state.ensureExtraction()
    assert.equal(h.state.blockFilter, 'rejected')
    const [pending] = h.state.visibleExtractionRows
    assert.equal(pending.id, marker.id)
    assert.equal(pending.indexed, true)
    const evidence = h.state.visibleReviewEvidence.get(pending.key)
    assert.match(evidence.urls[0], /extracted-assets\//)
    assert.equal(evidence.label, '内嵌原图')
    assert.equal(evidence.keepOriginal, true)
    assert.equal(evidence.recognitionKey, '')
    assert.equal(evidence.insertImageUrl, '')
    await h.state.reviewExtractionItem(pending, 'keep-image')
    assert.deepEqual(h.writes.filter(call => call.action === 'reviewExtractionBlock'), [{
      action: 'reviewExtractionBlock', id: 41, data: {
        action: 'keep-image', blockId: marker.id, page: 1, version: 'published',
        sourceRevision: artifact.sourceSha256, artifactRevision: 'c'.repeat(64),
      },
    }])
    assert.equal(h.state.pendingExtractionRows.length, 0)
    const retained = h.state.extractionRows.find(row => row.id === marker.id)
    assert.equal(retained.indexed, true)
    assert.equal(retained.text, marker.cleanText)
    await h.state.reviewExtractionItem(retained, 'keep-image')
    assert.equal(h.writes.filter(call => call.action === 'reviewExtractionBlock').length, 1)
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
    h.state.redrawFormulaCrop()
    assert.equal(h.state.formulaCropEditor.selection.rect, null)
    await h.state.saveFormulaCrop()
    assert.deepEqual(h.writes, [])
    h.state.changeFormulaCrop([0, 0, 601, 800])
    assert.equal(h.state.formulaCropEditor.selection.rect, null)
    h.state.changeFormulaCrop(manualRect)
    h.state.reviewOperation = { type: 'another-review' }
    assert.equal(h.state.reviewBlocksDisabled, true)
    await h.state.saveFormulaCrop()
    assert.deepEqual(h.writes, [{ action: 'saveExtractionBlockCrop', id: 41, data: { ...scope, rect: manualRect, expectedCropRevision: autoCrop.cropRevision } }])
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

test('unpreserved formula crop is pinned to the published version and keeps the selected list page', async () => {
  const basis = versionedMarkdown(), oldRevision = 'c'.repeat(64)
  const formulas = Array.from({ length: 24 }, (_, index) => ({ page: 2, blockId: 'old-' + index, latex: 'x+' + index, canRecognize: true }))
  const draft = { ...basis, retrievalReview: { ...basis.retrievalReview, publishedArtifactRevision: oldRevision, unpreservedFormulas: formulas } }
  const published = versionedMarkdown('published', { pages: [{ ...basis.pages[0], blocks: formulas.map(item =>
    ({ id: item.blockId, type: 'formula', indexed: true, latex: item.latex })) }] })
  let crop = { page: 2, width: 600, height: 800, coordinateUnit: 'pt', rect: null }
  const h = await harness({}, { extractionBlockCrop: () => crop, saveExtractionBlockCrop: (_, data) =>
    (crop = { ...crop, rect: data.rect, cropRevision: 'd'.repeat(64) }) })
  try {
    h.setExtractionLoader(() => ({ ...published, pendingUpgrade: true, scanCandidate: draft }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await flush()
    h.state.blockFilter = 'all'
    await flush()
    await h.state.changeExtractionPage(2)
    const item = h.state.visibleExtractionRows.find(row => row.publicationFormula).publicationFormula
    const next = formulas.find(formula => formula.blockId !== item.blockId)
    const before = h.state.publicationEvidenceKey(item), other = h.state.publicationEvidenceKey(next)
    assert.match(h.state.publicationFormulaCropUrl(item), /version=published/)
    await h.state.openPublishedFormulaSource(item)
    const scope = { version: 'published', sourceRevision: draft.sourceSha256, artifactRevision: oldRevision, page: 2, blockId: item.blockId }
    assert.deepEqual(h.cropReads[0].scope, scope)
    assert.equal(h.state.formulaCropEditor.selection.rect, null)
    h.state.changeFormulaCrop([10, 20, 160, 90])
    await h.state.saveFormulaCrop()
    assert.deepEqual(h.writes[0].data, { ...scope, rect: crop.rect, expectedCropRevision: '' })
    assert.notEqual(h.state.publicationEvidenceKey(item), before)
    assert.equal(h.state.publicationEvidenceKey(next), other)
    assert.equal(h.state.reviewVersion, 'candidate')
    assert.equal(h.state.readerTab, 'extraction')
    assert.equal(h.state.blockFilter, 'all')
    assert.equal(h.state.blockPage, 2)
    await h.state.openPublishedFormulaSource(item)
    assert.deepEqual(h.state.formulaCropEditor.selection.rect, crop.rect)
    h.state.redrawFormulaCrop()
    await h.state.cancelFormulaCrop()
    assert.equal(h.writes.length, 1)
    assert.equal(h.state.blockPage, 2)
  } finally { await h.close() }
})

test('a published accepted formula can redraw from its Markdown block and reopen the same crop from the original', async () => {
  const block = { id: 'reviewed', type: 'formula', indexed: true, quality: 'accepted', latex: 'x^2' }
  const report = versionedMarkdown('published', { pages: [{ page: 1, width: 400, height: 600, coordinateUnit: 'px', blocks: [block] }] })
  const crop = { width: 400, height: 600, coordinateUnit: 'px', rect: [5, 5, 95, 30], cropRevision: 'f'.repeat(64) }
  const h = await harness({}, { extractionBlockCrop: () => crop })
  try {
    h.setExtractionLoader(() => report)
    h.setMarkdownLoader(() => report)
    await h.state.openReader({ id: 41, ext: 'png' })
    h.state.switchReaderTab('text')
    await h.state.ensureMarkdown()
    await h.state.openMarkdownBlockSource({ ...block, page: 1 })
    assert.equal(h.state.formulaCropEditor.scope.version, 'published')
    assert.deepEqual(h.state.formulaCropEditor.selection.rect, crop.rect)
    await h.state.cancelFormulaCrop()
    assert.equal(h.state.readerTab, 'text')
    h.state.switchReaderTab('doc')
    assert.equal(h.state.locatedFormulaCrop.id, block.id)
    await h.state.reopenLocatedFormulaCrop()
    assert.deepEqual(h.cropReads[1].scope, h.cropReads[0].scope)
    await h.state.cancelFormulaCrop()
    assert.equal(h.state.readerTab, 'doc')
    h.state.switchReaderTab('extraction')
    await flush()
    const accepted = h.state.visibleExtractionRows.find(row => row.id === block.id)
    assert.equal(accepted.needsReview, false)
    await h.state.openReviewSource(accepted)
    assert.deepEqual(h.cropReads[2].scope, h.cropReads[0].scope)
    assert.deepEqual(h.writes, [])
  } finally { await h.close() }
})

function readyForPublication() {
  return versionedMarkdown('candidate', { retrievalReview: { required: true, canPublish: true, excludedOtherCount: 3,
    blockers: [], candidateSourceRevision: 'a'.repeat(64), candidateArtifactRevision: 'b'.repeat(64) } })
}

test('retrieval publication requires its separate confirmation and rejects version changes during review', async () => {
  const confirm = deferred()
  const h = await harness({ }, { confirm: () => confirm.promise })
  const ready = readyForPublication()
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
    h.state.switchReaderTab('text')
    await flush()
    assert.equal(h.state.readerMarkdown.selectedVersion, 'published')
    await h.state.selectMarkdownVersion('latest')
    assert.equal(h.state.readerMarkdown, ready)
  } finally { await h.close() }
})

for (const mode of ['preview', 'blocks']) {
  test(`publishing from a pinned report opens the published Markdown in ${mode} without rereading the removed draft`, async () => {
    const draft = readyForPublication()
    const published = versionedMarkdown('published', { candidateAvailable: false, retrievalReview: { required: false } })
    let saved = false
    const h = await harness({}, { publishScan: () => {
      saved = true
      return { id: 41, extraction: published, readPage: 1 }
    } })
    try {
      h.setExtractionLoader(() => saved ? published : { ...published, pendingUpgrade: true, scanCandidate: draft })
      h.setMarkdownLoader((_, version) => {
        if (!saved) return draft
        if (version !== 'published') throw new Error('合成候选稿已经失效')
        return published
      })
      await h.state.openReader({ id: 41, ext: 'pdf', readPage: 2, pendingUpgrade: true, scanProgress: draft }, null, 'extraction')
      await flush()
      await h.state.openReviewMarkdown(h.state.extractionRows[0])
      assert.equal(h.state.markdownVersion, 'candidate')
      h.state.markdownMode = mode
      await flush()
      await h.state.publishReviewedScan()
      assert.deepEqual(h.markdownVersionCalls.map(call => call.version), ['candidate', 'published'])
      assert.equal(h.state.markdownError, '')
      assert.equal(h.state.markdownVersion, 'published')
      assert.equal(h.state.readerMarkdown, published)
      assert.equal(h.state.markdownMode, mode)
      assert.equal(h.state.readerLayout.pages[0].blocks[0].text, published.markdown)
      assert.equal(h.state.readerPendingScan, null)
      assert.equal(h.state.readerCoverage.partial, false)
      assert.equal(h.state.reader.readPage, 2)
      assert.equal(h.state.canPublishSelectedScan, false)
      h.state.switchReaderTab('extraction')
      await flush()
      assert.equal(h.state.reviewVersion, 'published')
      assert.equal(h.state.reportExtraction, published)
    } finally { await h.close() }
  })
}

test('a failed publication keeps the draft and a late success cannot replace another reader', async () => {
  const pending = deferred()
  let calls = 0
  const h = await harness({}, { publishScan: () => {
    if (++calls === 1) throw new Error('合成发布失败')
    return pending.promise
  } })
  try {
    const draft = readyForPublication(), other = versionedMarkdown('candidate', { artifactRevision: 'e'.repeat(64) })
    h.setMarkdownLoader(id => id === 41 ? draft : other)
    await h.state.openReader({ id: 41, ext: 'pdf' })
    await h.state.selectMarkdownVersion('candidate')
    await h.state.publishReviewedScan()
    assert.equal(h.state.publicationError, '合成发布失败')
    assert.equal(h.state.markdownVersion, 'candidate')
    assert.equal(h.state.readerMarkdown, draft)
    const saving = h.state.publishReviewedScan()
    await flush()
    await h.state.openReader({ id: 42, ext: 'pdf' }, null, 'text')
    pending.resolve({ id: 41 })
    await saving
    assert.equal(h.state.reader.id, 42)
    assert.equal(h.state.readerMarkdown, other)
    assert.equal(h.state.markdownVersion, 'latest')
    assert.equal(h.state.publicationError, '')
    assert.deepEqual(h.markdownVersionCalls, [{ id: 41, version: 'candidate' }, { id: 42, version: 'latest' }])
  } finally { await h.close() }
})

test('a retired candidate retries latest only once for ordinary reading, never for a pinned review target', async () => {
  const h = await harness()
  const draft = readyForPublication(), published = versionedMarkdown('published')
  const conflict = Object.assign(new Error('新扫描版本已变化或已入库，请重新加载 Markdown'), { response: { status: 409 } })
  try {
    h.setExtractionLoader(() => ({ ...published, pendingUpgrade: true, scanCandidate: draft }))
    h.setMarkdownLoader((_, version) => {
      if (version === 'candidate') throw conflict
      return published
    })
    await h.state.openReader({ id: 41, ext: 'pdf' }, null, 'extraction')
    await flush()
    await h.state.openReviewMarkdown(h.state.extractionRows[0])
    assert.equal(h.state.readerTab, 'extraction')
    assert.match(h.messages.at(-1), /重新加载报告/)
    assert.deepEqual(h.markdownVersionCalls.map(call => call.version), ['candidate'])
    await h.state.selectMarkdownVersion('candidate')
    assert.equal(h.state.markdownVersion, 'latest')
    assert.equal(h.state.readerMarkdown, published)
    assert.equal(h.state.markdownError, '')
    h.setMarkdownLoader(() => { throw conflict })
    await h.state.selectMarkdownVersion('candidate')
    assert.equal(h.state.markdownError, conflict.message)
    assert.equal(h.state.markdownLoading, false)
    assert.deepEqual(h.markdownVersionCalls.map(call => call.version), ['candidate', 'candidate', 'latest', 'candidate', 'latest'])

    const old = deferred()
    h.setMarkdownLoader(async (_, version) => {
      if (version === 'candidate') { await old.promise; throw conflict }
      return published
    })
    const expired = h.state.selectMarkdownVersion('candidate')
    await h.state.selectMarkdownVersion('published')
    old.resolve()
    await expired
    assert.equal(h.state.markdownVersion, 'published')
    assert.equal(h.state.readerMarkdown, published)
    assert.equal(h.markdownVersionCalls.at(-1).version, 'published')
    assert.deepEqual(h.writes, [])
  } finally { await h.close() }
})

test('unpreserved published formulas use the existing pending list and retain into the pinned clean draft', async () => {
  const operation = deferred()
  const h = await harness({}, { resolvePublishedFormula: () => operation.promise })
  const formula = { page: 2, blockId: 'old-formula', latex: 'x+1', rect: [10, 20, 60, 40], canUsePublished: true, canBulkRetain: true }
  const conflict = { ...formula, blockId: 'conflict', canBulkRetain: false }
  const basis = versionedMarkdown()
  const published = versionedMarkdown('published', { pages: [{ ...basis.pages[0],
    blocks: [formula, conflict].map(item => ({ id: item.blockId, type: 'formula', rect: item.rect, latex: item.latex })) }] })
  const draft = { ...basis, retrievalReview: { ...basis.retrievalReview, publishedArtifactRevision: 'c'.repeat(64), unpreservedFormulas: [formula, conflict] } }
  const updated = { ...draft, artifactRevision: 'd'.repeat(64), retrievalReview: { ...draft.retrievalReview,
    candidateArtifactRevision: 'd'.repeat(64), canPublish: true, unpreservedFormulas: [] } }
  let selectedDraft = draft
  try {
    h.setMarkdownLoader(async () => selectedDraft)
    h.setExtractionLoader(async () => ({ ...published, pendingUpgrade: true, scanCandidate: selectedDraft }))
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
    assert.deepEqual(h.state.filteredFormulaChoices, { published: [], candidate: [] })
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

test('both filtered formula choices span every page, retain only eligible matches and pin both revisions', async () => {
  const h = await harness()
  const basis = versionedMarkdown()
  const formulas = Array.from({ length: 26 }, (_, i) => ({
    page: i % 2 + 1, blockId: 'old-' + i, latex: 'x+' + i, canUsePublished: true, canBulkRetain: true, confidence: 0.85,
  }))
  Object.assign(formulas[21], { page: 2, candidateBlockId: 'same-id', candidateLatex: 'y+2', canUseCandidate: true, canBulkRetain: false })
  formulas[22].confidence = 0.9
  formulas[23].latex = 'z+2'
  formulas[24].latex = 'x+{'
  formulas[25].coveringContent = { blockId: 'code', groupKey: 'code-cover', text: 'x+1' }
  try {
    const draft = { ...basis, retrievalReview: { ...basis.retrievalReview,
      publishedArtifactRevision: 'c'.repeat(64), unpreservedFormulas: formulas } }
    h.setExtractionLoader(async () => ({ ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: draft }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    h.state.switchReaderTab('extraction')
    await h.state.ensureExtraction()
    assert.equal(h.state.reviewVersion, 'candidate')
    assert.equal(h.markdownCalls.length, 0)
    h.state.blockFilter = 'all'
    assert.equal(h.state.matchingExtractionRows.length, 26)
    assert.equal(h.state.matchingExtractionRows.some(row => row.id === 'same-id'), false)
    h.state.resultFilters = { type: 'formula', keyword: 'x+', minConfidence: 85, maxConfidence: 85 }
    assert.equal(h.state.filteredFormulaChoices.published.length, 22)
    assert.equal(h.state.visibleExtractionRows.length, 20)
    const scope = { sourceRevision: 'a'.repeat(64), artifactRevision: 'b'.repeat(64), publishedArtifactRevision: 'c'.repeat(64) }
    await h.state.resolveFilteredFormulas('published')
    assert.match(h.prompts[0][0], /22 项.*1 项会替换当前公式或文本/)
    assert.deepEqual(h.writes[0], { action: 'resolvePublishedFormulas', id: 41, data: {
      ...scope, choice: 'published', blocks: formulas.slice(0, 22).map(({ page, blockId }) => ({ page, blockId })),
    } })
    h.state.blockFilter = 'rejected'
    await h.state.resolveFilteredFormulas('candidate')
    assert.deepEqual(h.writes[1], { action: 'resolvePublishedFormulas', id: 41, data: {
      ...scope, choice: 'candidate', blocks: [{ page: 2, blockId: 'old-21' }],
    } })
    h.state.blockFilter = 'indexed'
    await h.state.resolveFilteredFormulas('candidate')
    assert.equal(h.writes.length, 2)
  } finally { await h.close() }
})

test('changing the filter while confirming a bulk formula choice does not save the former selection', async () => {
  const confirmation = deferred()
  const h = await harness({}, { confirm: () => confirmation.promise })
  try {
    const basis = versionedMarkdown()
    const formulas = [{ page: 2, blockId: 'old', latex: 'x+2', canUsePublished: true }]
    const draft = { ...basis, retrievalReview: { ...basis.retrievalReview,
      publishedArtifactRevision: 'c'.repeat(64), unpreservedFormulas: formulas } }
    h.setExtractionLoader(async () => ({ ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: draft }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    await h.state.openPublicationFormulaReview()
    const request = h.state.resolveFilteredFormulas('published')
    await flush()
    assert.equal(h.prompts.length, 1)
    h.state.resultFilters = { type: 'code' }
    confirmation.resolve()
    await request
    assert.deepEqual(h.writes, [])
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
    await h.state.resolveFilteredFormulas('published')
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

test('published formula review saves literal code and language for either manual or recognition correction', async () => {
  const h = await harness()
  const basis = versionedMarkdown()
  const formula = { page: 2, blockId: 'old-code', latex: 's=1', rect: [10, 20, 60, 40], canRecognize: true }
  const draft = { contentType: 'code', content: 'value = pattern.sub(r"\\d+", " ", value).strip()', language: 'python' }
  try {
    h.setExtractionLoader(async () => ({ ...versionedMarkdown('published'), pendingUpgrade: true, scanCandidate: {
      ...basis, retrievalReview: { ...basis.retrievalReview, publishedArtifactRevision: 'c'.repeat(64), unpreservedFormulas: [formula] },
    } }))
    await h.state.openReader({ id: 41, ext: 'pdf' })
    await h.state.openPublicationFormulaReview()
    await h.state.resolvePublicationFormula(formula, 'code', { contentType: 'formula', content: 'x=1' })
    await h.state.resolvePublicationFormula(formula, 'code', draft)
    await h.state.resolvePublicationFormula(formula, 'recognized', draft)
    assert.deepEqual(h.writes, ['code', 'recognized'].map(choice => ({
      action: 'resolvePublishedFormula', id: 41, data: {
        sourceRevision: 'a'.repeat(64), artifactRevision: 'b'.repeat(64), publishedArtifactRevision: 'c'.repeat(64),
        page: 2, blockId: 'old-code', choice, ...draft,
      },
    })))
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

test('EPUB single-image and batch recognition share verified image evidence for pending text and code', async () => {
  const hash = 'd'.repeat(64), src = `assets/${hash}.png`
  const parent = id => ({ id, page: 2, type: 'figure', src, quality: 'non_text' })
  const marker = (id, type) => ({
    id: id + '-local-scan', page: 2, type, src, quality: type === 'code' ? 'local_scan_review' : 'accepted', indexed: type === 'para',
    cleanText: type === 'code' ? 'run();' : '合成图片文字', presentation: { sourceRef: `local-scan:epub-image-v1:${src}` },
    latexMessage: '合成扫描；结果：needs_review；尝试次数：1',
  })
  const artifact = versionedMarkdown('published', {
    pages: [{ page: 2, coordinateUnit: 'chapter', blocks: [
      parent('text'), marker('text', 'para'), parent('code'), marker('code', 'code'), marker('missing-parent', 'code'),
      parent('duplicate'), marker('duplicate', 'code'), { id: 'duplicate', type: 'heading', cleanText: '重复标识' },
      parent('done'), { ...marker('done', 'para'), latexMessage: '合成扫描；结果：needs_review；已人工核对' },
    ] }], assets: [{ name: src, sha256: hash, bytes: 80, mediaType: 'image/png' }],
  })
  const h = await harness({}, {
    basicOcrAvailable: true, multimodalCapability: { available: true },
    recognizeExtractionBlock: (_id, request) => ({ content: '合成候选', contentType: request.blockId.startsWith('code') ? 'code' : 'text', method: request.method }),
  })
  try {
    h.setExtractionLoader(async () => artifact)
    await h.state.openReader({ id: 41, ext: 'epub', size: 125 * 1024 * 1024 })
    h.state.switchReaderTab('extraction')
    await h.state.ensureExtraction()
    await flush()
    assert.equal(h.state.batchScope.version, 'published')
    assert.deepEqual(h.state.filteredRecognizableRows.map(row => row.id), ['text-local-scan', 'code-local-scan'])
    const help = await renderReportHelp(h.state)
    assert.match(help, /图片文字与代码/)
    assert.match(help, /排除识别文字/)
    assert.doesNotMatch(help, /公式核对|采用当前公式/)
    const imageOcr = () => h.state.imageRecognitionMethods.find(option => option.value === 'ocr')
    assert.equal(imageOcr().label, '文字 OCR', 'older services can omit the endpoint location')
    const caps = h.state.extractionCaps
    for (const localEndpoint of [true, false]) {
      h.state.extractionCaps = { ...caps, localEndpoint }
      assert.deepEqual(imageOcr(), { value: 'ocr', available: true, localEndpoint, label: localEndpoint ? '本地 OCR' : '文字 OCR' })
      assert.deepEqual(h.state.imageRecognitionMethods.filter(option => option.value !== 'ocr'), h.state.reviewRecognitionMethods.filter(option => option.value !== 'ocr'))
    }
    for (const [name, type, method] of [['text', 'text', 'ocr'], ['code', 'code', 'vision']]) {
      const row = h.state.visibleExtractionRows.find(block => block.id === name + '-local-scan')
      const evidence = h.state.visibleReviewEvidence.get(row.key)
      assert.deepEqual(evidence.urls, [`/api/files/41/extracted-assets/${hash}.png?sourceRevision=${artifact.sourceSha256}`])
      assert.equal(evidence.formulaCrop, '')
      assert(evidence.recognitionKey)
      assert.equal((await h.state.recognizeExtractionItem(row, method)).contentType, type)
      assert.deepEqual(h.writes.at(-1), { action: 'recognizeExtractionBlock', id: 41, data: {
        page: 2, blockId: row.id, version: 'published', sourceRevision: artifact.sourceSha256, artifactRevision: artifact.artifactRevision, method,
      } })
      assert.equal(await h.state.recognizeExtractionItem(row, 'deepseek_ocr'), null)
    }
    for (const id of ['missing-parent-local-scan', 'duplicate-local-scan', 'done-local-scan']) {
      assert.equal(await h.state.recognizeExtractionItem(h.state.extractionRows.find(row => row.id === id), 'ocr'), null)
    }
    assert.equal(h.writes.filter(call => call.action === 'recognizeExtractionBlock').length, 2)
    assert.equal(h.writes.filter(call => call.action === 'reviewExtractionBlock').length, 0)
    const chapter = artifact.pages[0]
    h.setExtractionLoader(() => ({ ...artifact, pages: [{ ...chapter, blocks: [...chapter.blocks,
      { id: 'formula', type: 'formula', latex: 'x^2', indexed: true, quality: 'accepted' },
    ] }] }))
    await h.state.ensureExtraction(true)
    const mixedHelp = await renderReportHelp(h.state)
    assert.match(mixedHelp, /图片文字与代码/)
    assert.match(mixedHelp, /公式核对/)
    assert.equal((mixedHelp.match(/aria-label="结构化内容块核对说明"/g) || []).length, 1)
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

test('EPUB filtered actions span every matching page and confirm only the checked selection and current job', async () => {
  const hash = 'd'.repeat(64), src = 'assets/' + hash + '.png'
  const page = (page, start, end) => ({ page, coordinateUnit: 'chapter', blocks: Array.from({ length: end - start }, (_, n) => {
    const i = n + start, id = 'sample-' + i
    const code = i < 25
    return [{ id, type: 'figure', src, quality: 'non_text' }, { id: id + '-local-scan', type: code ? 'code' : 'para',
      src, cleanText: code ? 'verify(' + i + ');' : '合成段落', confidence: i === 24 ? null : .84918,
      quality: code ? 'local_scan_review' : 'accepted', indexed: !code,
      latexMessage: '合成扫描；结果：needs_review；尝试次数：1', presentation: { sourceRef: 'local-scan:epub-image-v1:' + src } }]
  }).flat() })
  let artifact = versionedMarkdown('published', { assets: [{ name: src, sha256: hash, bytes: 80, mediaType: 'image/png' }],
    pages: [page(1, 0, 12), page(2, 12, 26)] })
  let job = null
  const h = await harness({}, {
    basicOcrAvailable: true, blockRecognitionJob: () => job,
    startBlockRecognitionJob: (_, data) => (job = { id: 'filtered-epub', method: data.method, explicitSelection: true,
      status: 'completed', done: 24, ready: 23, failed: 1, skipped: 0, total: data.blocks.length }),
    previewBulk: (_, data) => ({ ...data, confirmable: data.blocks.length - 1, recognized: data.recognitionJobId ? data.blocks.length - 1 : 0,
      skipped: [{ ...data.blocks.at(-1), reason: '需单项核对' }] }),
    confirmBulk: (_, data) => {
      const ids = new Set(data.blocks.slice(0, -1).map(ref => ref.blockId))
      artifact = { ...artifact, artifactRevision: 'f'.repeat(64), pages: artifact.pages.map(page => ({ ...page,
        blocks: page.blocks.map(block => ids.has(block.id) ? { ...block, indexed: true, latexMessage: '已人工核对' } : block) })) }
      return { confirmed: 22, recognized: 22, skipped: [{ ...data.blocks.at(-1), reason: '候选已失效' }] }
    },
  })
  try {
    h.setExtractionLoader(() => artifact)
    await h.state.openReader({ id: 71, ext: 'epub' })
    h.state.switchReaderTab('extraction')
    await flush()
    h.state.blockFilter = 'rejected'
    h.state.resultFilters = { type: 'code', keyword: 'VERIFY', minConfidence: 85, maxConfidence: 85, unknownOnly: false }
    await flush()
    const refs = h.state.filteredRecognizableRows.map(row => ({ page: row.page, blockId: row.id }))
    assert.equal(refs.length, 24)
    assert.equal(h.state.visibleExtractionRows.length, 20)
    await h.state.changeExtractionPage(2)
    assert.equal(h.state.visibleExtractionRows.length, 4)
    h.state.batchMethod = 'ocr'
    await h.state.controlBatchRecognition('start')
    await flush()
    const start = h.writes.find(call => call.action === 'startBlockRecognitionJob')
    assert.deepEqual(start.data.blocks, refs)
    assert.equal(h.state.resultFilters.keyword, 'VERIFY')
    assert.equal(h.state.blockPage, 2)
    await new Promise(resolve => setTimeout(resolve, 260))
    assert.equal(h.state.bulkCheck.recognized, 23)
    assert.deepEqual(h.state.bulkCheck.reasons, [{ reason: '需单项核对', count: 1 }])
    assert.equal(h.state.bulkConfirmReady, true)
    assert.equal(h.bulkChecks.at(-1).data.recognitionJobId, 'filtered-epub')
    assert.ok(h.recognitionResultCalls.every(call => call.data.blocks.length <= 20))
    await h.state.confirmFilteredResults()
    await flush()
    const write = h.writes.find(call => call.action === 'confirmExtractionBlocks')
    assert.deepEqual(write.data, { version: 'published', sourceRevision: start.data.sourceRevision, artifactRevision: start.data.artifactRevision,
      recognitionJobId: 'filtered-epub', blocks: refs.slice(0, -1) })
    assert.deepEqual(h.state.bulkNotice, { confirmed: 22, recognized: 22, skipped: 2,
      reasons: [{ reason: '需单项核对', count: 1 }, { reason: '候选已失效', count: 1 }] })
    assert.equal(h.state.blockPage, 1)
    assert.deepEqual(h.state.matchingExtractionRows.map(row => row.id), ['sample-22-local-scan', 'sample-23-local-scan'])
    h.state.resultFilters = { ...h.state.resultFilters, minConfidence: 99, maxConfidence: 1 }
    await flush()
    assert.equal(h.state.invalidResultRange, true)
    assert.deepEqual(h.state.matchingExtractionRows, [])
    assert.equal(h.state.canStartBatch, false)
    assert.equal(h.state.bulkConfirmReady, false)
    h.state.resultFilters = { ...h.state.resultFilters, unknownOnly: true }
    assert.equal(h.state.invalidResultRange, false)
    assert.deepEqual(h.state.matchingExtractionRows.map(row => row.id), ['sample-24-local-scan'])
    await h.state.showExtractionReview('sample-24-local-scan', 2)
    assert.equal(h.state.resultFilters.unknownOnly, true)
    await h.state.showExtractionReview('sample-25-local-scan', 2)
    assert.equal(h.state.hasResultFilters, false, 'an explicit link to a hidden row clears conflicting filters')
    assert.ok(h.state.visibleExtractionRows.some(row => row.id === 'sample-25-local-scan'))
  } finally { await h.close() }
})

test('bulk preflight ignores aborted results after a Word keyword change and blocks stale or failed verification', async () => {
  const obsolete = deferred(), blocks = ['甲', '乙'].map((cleanText, i) => ({ id: 'word-' + i, type: 'para', indexed: false, cleanText }))
  const artifact = versionedMarkdown('published', { pages: [{ page: 1, coordinateUnit: 'paragraph', blocks }] })
  let fail = false
  const h = await harness({}, { previewBulk: (_, data) => {
    if (data.blocks.length === 2) return obsolete.promise
    if (fail) throw Error('合成版本失效')
    return { ...data, confirmable: 1, recognized: 0, skipped: [] }
  } })
  try {
    h.setExtractionLoader(() => artifact)
    await h.state.openReader({ id: 72, ext: 'docx' })
    h.state.switchReaderTab('extraction')
    await flush()
    h.state.blockFilter = 'rejected'
    await new Promise(resolve => setTimeout(resolve, 260))
    assert.equal(h.bulkChecks.length, 1)
    assert.equal(h.state.filteredRecognizableRows.length, 0)
    h.state.resultFilters = { ...h.state.resultFilters, keyword: '甲' }
    await flush()
    assert.equal(h.bulkChecks[0].signal.aborted, true)
    obsolete.resolve({ version: 'published', artifactRevision: artifact.artifactRevision, confirmable: 2 })
    await flush()
    assert.equal(h.state.bulkConfirmReady, false)
    await new Promise(resolve => setTimeout(resolve, 260))
    assert.equal(h.state.bulkCheck.confirmable, 1)
    assert.deepEqual(h.bulkChecks.at(-1).data.blocks, [{ page: 1, blockId: 'word-0' }])
    fail = true
    h.state.resultFilters = { ...h.state.resultFilters, keyword: '乙' }
    await new Promise(resolve => setTimeout(resolve, 260))
    assert.match(h.state.bulkCheckError, /版本失效/)
    await h.state.confirmFilteredResults()
    assert.equal(h.state.bulkConfirmReady, false)
    assert.equal(h.writes.some(item => item.action === 'confirmExtractionBlocks'), false)
    for (const skipped of [[], [{ page: 99, blockId: 'foreign' }], [blocks[0], blocks[0]]]) {
      assert.throws(() => h.state.verifiedBulkPreview('scope', h.bulkChecks[0].data,
        { ...h.bulkChecks[0].data, confirmable: 1, recognized: 1, skipped }), /无法核实/)
    }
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
      { action: 'startBlockRecognitionJob', id, data: { ...scope, artifactRevision, method: 'deepseek_ocr',
        blocks: blocks.slice(1).map(block => ({ page: 2, blockId: block.id })) } },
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
    assert.match(source, /每项生成候选，确认后收录/)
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
    assert.match(source, /:aria-describedby="'file-cloud-formula-review-hint-' [+] reader[.]id"/)
    assert.match(source, /原文裁图和现有 LaTeX 发给 {{ cloudFormulaTarget }}。{{ cloudFormulaReviewHelp }}/)
    assert.match(h.state.cloudFormulaReviewHelp, /一致时自动确认.*复杂公式.*渲染图.*最多重试 2 次.*费用.*由你确认/)
    assert.match(source, /batchMethod === 'vision' && filteredRecognizableRows\.some\(row => row\.type === 'formula'\).*原文裁图、LaTeX 和渲染图.*同一模型.*最多重试 2 次.*费用/)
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
    assert.match(h.state.automaticFormulaReviewHelp, /配置.*云端模型后.*复杂公式.*渲染图.*最多重试 2 次.*费用/)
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
    assert.match(h.state.automaticFormulaReviewHelp, /扫描完成后.*原文裁图和现有 LaTeX 发给 合成云端 \/ 合成视觉模型.*自动核对.*复杂公式.*渲染图.*最多重试 2 次.*费用.*由你确认/)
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

test('batch update sends only the files selected when opening the recognition options', async () => {
  const h = await harness({}, { deepSeekOcrCapability: { available: true, official: true } })
  try {
    await h.state.startMarkdownMigration()
    h.state.openMarkdownMigration()
    assert.equal(h.state.migrationOptionsOpen, false)
    h.setResult({ list: [
      { id: 11, originName: '合成资料一.pdf', ext: 'pdf' },
      { id: 12, originName: '合成资料二.png', ext: 'png' },
      { id: 13, originName: '合成未选资料.pdf', ext: 'pdf' },
    ], total: 3 })
    await h.state.load()
    const rows = h.state.explorerRows
    h.state.onSelectionChange(rows.filter(row => row.__explorerKey !== 'file:13'))
    h.state.openMarkdownMigration()
    await flush()
    assert.equal(h.state.migrationOptionsOpen, true)
    assert.equal(h.state.migrationMethod, 'ocr')
    assert.deepEqual(h.state.migrationTargets.map(file => file.id), [11, 12])
    assert.deepEqual(h.writes, [])
    h.state.migrationMethod = 'vision'
    await h.state.startMarkdownMigration()
    assert.equal(h.state.migrationMethodAvailable, false)
    assert.deepEqual(h.writes, [])
    const pending = deferred()
    h.setMigrationLoader(() => pending.promise)
    h.state.onSelectionChange(rows.filter(row => row.__explorerKey === 'file:13'))
    h.state.migrationMethod = 'deepseek_ocr'
    await h.state.startMarkdownMigration()
    await h.state.startMarkdownMigration()
    assert.deepEqual(h.writes, [{ action: 'migrateMarkdown', method: 'deepseek_ocr', fileIds: [11, 12] }])
    assert.equal(h.state.migrationOptionsOpen, false)
    assert.equal(h.state.migrationBusy, true)
    pending.resolve({ id: 'migration-job-1', status: 'completed', done: 2, total: 2, failed: 0 })
    await flush()
    assert.equal(h.state.migrationJob.status, 'completed')
    assert.equal(h.state.migrationBusy, false)
  } finally { await h.close() }
})

test('resetting a paused scan requires explicit confirmation, clears earlier results and returns to manual scanning', async () => {
  const confirm = deferred(), token = 'b'.repeat(64), empty = { status: 'not_processed', pages: [] }
  const file = { id: 41, originName: '合成扫描.pdf', ext: 'pdf', readPage: 6 }
  let report = { ...syntheticExtraction(), resetRevision: token, pendingUpgrade: true, scanCandidate: versionedMarkdown() }
  const h = await harness({}, { confirm: () => confirm.promise, detail: () => file,
    resetScanResults: () => { report = empty; return { reset: true } } })
  try {
    h.setExtractionLoader(() => report)
    await h.state.openReader(file, null, 'extraction')
    await flush()
    const job = { id: 'synthetic-scan-job', fileId: '41', kind: 'structure' }
    h.state.pageJobs = { 41: { ...job, status: 'running' } }
    assert.equal(h.state.canResetScan, false)
    h.state.pageJobs = { 41: { ...job, status: 'paused' } }
    assert.equal(h.state.canResetScan, true)
    const resetting = h.state.resetScanResults()
    await flush()
    assert.match(h.prompts.at(-1)[0], /合成扫描\.pdf.*已发布正文.*待审核稿.*原文件和阅读位置保留/)
    assert.equal(h.writes.length, 0)
    confirm.resolve()
    await resetting
    await flush()
    assert.deepEqual(h.writes, [{ action: 'resetScanResults', id: 41, resetRevision: token }])
    assert.equal(h.state.readerTab, 'extraction')
    assert.equal(h.state.reader.readPage, 6)
    assert.equal(h.state.readerPageJob, null)
    assert.equal(h.state.scanCandidate, null)
    assert.equal(h.state.readerCleaningAction, '开始清洗')
    assert.equal(h.state.canResetScan, false)
    assert.doesNotMatch(source, /处理公式与图片/)
  } finally { await h.close() }
})

test('cancelling reset or changing the displayed revision does not delete scan results', async () => {
  const confirm = deferred()
  let cancel = true
  const h = await harness({}, { confirm: async () => { if (cancel) throw new Error('cancel'); await confirm.promise } })
  try {
    let report = { ...syntheticExtraction(), resetRevision: 'a'.repeat(64) }
    h.setExtractionLoader(() => report)
    await h.state.openReader({ id: 41, originName: '合成.pdf', ext: 'pdf' }, null, 'extraction')
    await flush()
    await h.state.resetScanResults()
    cancel = false
    const resetting = h.state.resetScanResults()
    report = { ...report, resetRevision: 'b'.repeat(64) }
    await h.state.ensureExtraction(true)
    confirm.resolve()
    await resetting
    assert.equal(h.writes.length, 0)
    assert.match(h.state.scanResetError, /已更新/)
    assert.equal(h.state.canResetScan, true)
  } finally { await h.close() }
})

const linkedMediaId = '11111111-1111-4111-8111-111111111111'
const linkedMigrationId = '22222222-2222-4222-8222-222222222222'

test('EPUB image recognition uses its existing publication and local OCR from both reader actions', async () => {
  const artifact = { status: 'ok', format: 'markdown', markdown: '合成插图', pages: [
    { page: 1, coordinateUnit: 'chapter', blocks: [{ id: 'figure', type: 'figure', src: `assets/${'a'.repeat(64)}.png` }] },
  ] }
  for (const tab of ['text', 'extraction']) {
    const h = await harness({}, { basicOcrAvailable: tab === 'text', structureCapability: { available: tab === 'extraction' } })
    try {
      h.setExtractionLoader(async () => artifact)
      h.setMarkdownLoader(async () => artifact)
      h.setMediaLoader(() => new Promise(() => {}))
      await h.state.openReader({ id: 41, ext: 'epub' })
      await flush()
      assert.equal(h.writes.length, 0)
      h.state.switchReaderTab(tab)
      await flush()
      assert.equal(h.state.epubScanUnavailable, '')
      assert.equal(h.state.readerCleaningAction, '识别图片文字与代码')
      if (tab === 'text') await h.state.processReaderMedia()
      else await h.state.runReaderCleaning()
      assert.deepEqual(h.writes, [{ action: 'processMedia', id: 41, force: false, localScan: true }])
    } finally { await h.close() }
  }
})

test('finished EPUB OCR stays complete while the reader reviews recognized images', async () => {
  const h = await harness({}, { basicOcrAvailable: true })
  const artifact = { status: 'ok', format: 'markdown', pages: [
    { page: 1, coordinateUnit: 'chapter', blocks: [{ id: 'picture', type: 'figure', src: `assets/${'a'.repeat(64)}.png` }] },
  ], localScanProgress: { requested: true, regions: 3, completed: 2, actualAttempted: 3, unattempted: 0, failed: 0, needsReview: 1 } }
  try {
    h.setExtractionLoader(async () => artifact)
    h.setMarkdownLoader(async () => artifact)
    await h.state.openReader({ id: 41, ext: 'epub' })
    for (const tab of ['extraction', 'text']) {
      h.state.switchReaderTab(tab)
      await flush()
      assert.equal(h.state.epubScanSummary, '插图识别完成 · 3 / 3 · 1 张待核对')
      await h.state.processReaderMedia()
    }
    assert.deepEqual(h.writes, [])
  } finally { await h.close() }
})

test('EPUB file jobs discovered together remain independent and an unavailable OCR service cannot be started', async () => {
  const jobs = [41, 42].map(id => ({ id: `automatic-${id}`, fileId: String(id), kind: 'media', localScan: true, status: 'running' }))
  const h = await harness({}, { activeCleaningJobs: () => jobs, mediaLoader: () => new Promise(() => {}) })
  try {
    await flush()
    assert.deepEqual(h.mediaJobCalls, ['automatic-41', 'automatic-42'])
    assert.deepEqual(h.state.documentJobs.map(item => item.title), ['图片文字与代码识别', '图片文字与代码识别'])
    await h.state.openReader({ id: 41, ext: 'epub' })
    assert.equal(h.state.mediaJob.id, 'automatic-41')
    await h.state.openReader({ id: 42, ext: 'epub' })
    assert.equal(h.state.mediaJob.id, 'automatic-42')
    await h.state.openReader({ id: 43, ext: 'epub' })
    h.state.switchReaderTab('text')
    await flush()
    assert.equal(h.state.mediaJob, null)
    assert.match(h.state.epubScanUnavailable, /本地 OCR.*不可用/)
    await h.state.processReaderMedia()
    assert.equal(h.writes.length, 0)
  } finally { await h.close() }
})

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
