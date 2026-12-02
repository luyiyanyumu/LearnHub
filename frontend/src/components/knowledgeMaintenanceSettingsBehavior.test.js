import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { compileScript, parse } from '@vue/compiler-sfc'
import * as vue from 'vue'
import * as modelProfileView from '../utils/modelProfileView.js'
import * as knowledgeSettings from '../utils/knowledgeSettings.js'
import * as knowledgeIndexView from '../utils/knowledgeIndexView.js'

const source = readFileSync(new URL('./KnowledgeSettingsPanel.vue', import.meta.url), 'utf8')
const compiled = compileScript(parse(source).descriptor, { id: 'kb-maintenance-settings' }).content
const setup = compiled.replace(/^import\s+([\s\S]*?)\s+from\s+['"]([^'"]+)['"]\s*;?\r?$/gm,
  (_, names, from) => `const ${names.replace(/\bas\b/g, ':')} = modules[${JSON.stringify(from)}]`).replace('export default', 'return')

function mountPanel(enabled, initial = {}) {
  const previousWindow = globalThis.window
  globalThis.window = new EventTarget()
  const calls = [], messages = []
  const fields = [
    { key: 'chunkTarget', label: '示例目标长度', type: 'number', min: 200, max: 4000, default: 800, requiresRebuild: true, group: 'index' },
    { key: 'chunkStrategy', label: '切割方式', type: 'select', default: 'structure', options: [{ value: 'structure' }, { value: 'semantic_long' }], requiresRebuild: true, group: 'index' },
    { key: 'semanticMinChars', label: '语义切割起始长度', type: 'number', min: 2000, max: 100000, default: 4000, requiresRebuild: true, group: 'index' },
    { key: 'semanticBreakpointPercentile', label: '语义边界百分位', type: 'number', min: 50, max: 99, default: 85, requiresRebuild: true, group: 'index' },
    { key: 'vectorBackend', label: '向量检索后端', type: 'select', default: 'mysql', options: [{ label: 'MySQL', value: 'mysql' }, { label: 'Milvus', value: 'milvus' }], group: 'index' },
    { key: 'milvusIndexType', label: 'Milvus 检索方式', type: 'select', default: 'ann', options: [{ label: '近似最近邻（ANN）', value: 'ann' }, { label: '精确全量扫描（FLAT）', value: 'flat' }], group: 'index' },
    { key: 'milvusUri', label: 'Milvus 服务地址', type: 'text', default: 'http://milvus.example.test:19530', group: 'index' },
  ]
  let stale = false
  const defaults = Object.fromEntries(fields.map(field => [field.key, field.default]))
  let savedValues = { ...defaults, ...initial.values }
  let annReady = false, statusReads = 0, syncs = 0
  let overrides = initial.status || {}
  let maintenanceState = { enabled, pending: false }
  const snapshot = () => ({ fields, values: { ...savedValues }, defaults, needsRebuild: stale })
  const modules = {
    vue,
    'element-plus': { ElMessage: { success: value => messages.push(value), info: value => messages.push(value) } },
    '../api': { kbApi: {
      async settings() { return snapshot() },
      async status() {
        statusReads++
        const { vectorBackend, milvusIndexType } = savedValues
        const active = vectorBackend === 'milvus' && annReady
        return { configured: true, enabled: true, stale, vectorBackend, annReady, ...(!initial.legacy && {
          milvusIndexType, milvusReady: active, milvusHealthy: true,
          activeVectorBackend: active ? 'milvus' : 'mysql', activeVectorSearchMode: active ? milvusIndexType : 'flat',
        }), ...overrides }
      },
      async saveSettings(changes) {
        calls.push(changes)
        savedValues = { ...savedValues, ...changes }
        stale ||= fields.some(field => field.requiresRebuild && field.key in changes)
        maintenanceState.pending = true
        if (['vectorBackend', 'milvusIndexType', 'milvusUri'].some(key => key in changes)) annReady = false
        return snapshot()
      },
      async syncVector() { syncs++; annReady = true; return { synced: true } },
      rebuild() { throw new Error('saving must not rebuild in the browser') },
    } },
    '../api/knowledgeMaintenance.js': { knowledgeMaintenanceApi: { async status() { return { message: enabled ? '配置变更待后台维护，尚未更新完成' : '自动维护已关闭', ...maintenanceState } } } },
    '../utils/modelProfileView': modelProfileView, '../utils/knowledgeSettings': knowledgeSettings, '../utils/knowledgeIndexView': knowledgeIndexView,
  }
  const component = new Function('modules', setup)(modules)
  component.render = () => null
  const renderer = vue.createRenderer({ createElement: tag => ({ tag, children: [] }), createText: text => ({ text }), createComment: text => ({ text }), insert: (child, parent) => parent.children.push(child), remove() {}, setText() {}, setElementText() {}, patchProp() {}, parentNode: () => null, nextSibling: () => null })
  const app = renderer.createApp(component, { active: false })
  app.mount({ children: [] })
  return {
    state: app._instance.setupState, calls, messages,
    get statusReads() { return statusReads }, get syncs() { return syncs },
    updateStatus(next) { overrides = next },
    updateMaintenance(next, complete = false) { maintenanceState = { enabled, ...next }; if (complete) annReady = true },
    cleanup() { app.unmount(); globalThis.window = previousWindow },
  }
}

test('saving rebuild-sensitive parameters shows real backend pending state and never starts a browser rebuild', async () => {
  const h = mountPanel(true)
  try {
    await h.state.load()
    assert.equal(h.state.summaryText, '等待建立索引')
    h.state.values.chunkTarget = 900
    assert.equal(await h.state.save(), true)
    assert.deepEqual(h.calls, [{ chunkTarget: 900 }])
    assert.equal(h.state.maintenance.pending, true)
    assert.equal(h.state.dirty, false)
    assert.match(h.messages.at(-1), /配置变更待后台维护，尚未更新完成/)
    assert.equal(h.state.needsRebuild, true)
    assert.equal(h.state.summaryText, '索引待更新')
  } finally { h.cleanup() }
})

test('saved settings honor disabled automatic maintenance and retain a visible maintenance entry hint', async () => {
  const h = mountPanel(false)
  try {
    await h.state.load()
    h.state.values.chunkTarget = 900
    await h.state.save()
    assert.match(h.messages.at(-1), /自动维护已关闭/)
    assert.match(h.state.maintenanceHint, /立即维护/)
    assert.doesNotMatch(h.messages.at(-1), /后台将自动/)
  } finally { h.cleanup() }
})

test('the existing settings panel exposes optional semantic chunking and saves its rebuild-sensitive parameters together', async () => {
  const h = mountPanel(false)
  try {
    await h.state.load()
    assert.ok(h.state.visibleFields.some(field => field.key === 'chunkStrategy'))
    h.state.category = 'index'
    assert.ok(h.state.visibleFields.some(field => field.key === 'semanticMinChars'))
    assert.ok(h.state.visibleFields.some(field => field.key === 'semanticBreakpointPercentile'))
    h.state.values.chunkStrategy = 'semantic_long'
    h.state.values.semanticMinChars = 6000
    h.state.values.semanticBreakpointPercentile = 90
    assert.equal(h.state.rebuildChanges.length, 3)
    assert.match(h.state.chunkingHint, /笔记、速查卡和短资料保留结构切割/)
    assert.match(h.state.chunkingHint, /增加重建耗时/)
    assert.equal(await h.state.save(), true)
    assert.deepEqual(h.calls, [{ chunkStrategy: 'semantic_long', semanticMinChars: 6000, semanticBreakpointPercentile: 90 }])
    assert.equal(h.state.values.chunkStrategy, 'semantic_long')
    assert.equal(h.state.dirty, false)
    assert.equal(h.state.needsRebuild, true)
  } finally { h.cleanup() }
})

test('Milvus fields appear for a Milvus selection and flat mode only saves changed values before syncing', async () => {
  const h = mountPanel(false)
  try {
    await h.state.load()
    assert.equal(h.state.visibleFields[0].key, 'vectorBackend')
    assert.ok(h.state.visibleFields.every(field => !field.key.startsWith('milvus')))
    h.state.filter = 'milvus'
    assert.ok(h.state.visibleFields.every(field => !field.key.startsWith('milvus')))
    h.state.filter = ''
    h.state.values.vectorBackend = 'milvus'
    assert.deepEqual(h.state.visibleFields.slice(0, 3).map(field => field.key), ['vectorBackend', 'milvusIndexType', 'milvusUri'])
    assert.deepEqual(h.state.visibleFields[1].options.map(option => option.label), ['近似最近邻（ANN）', '精确全量扫描（FLAT）'])
    h.state.values.milvusIndexType = 'flat'
    assert.equal(h.state.syncChanges, true)
    assert.equal(h.state.rebuildChanges.length, 0)
    assert.equal(h.state.configuredVectorLabel, 'MySQL · 全量扫描')
    await h.state.syncVector()
    assert.equal(h.syncs, 0)

    assert.equal(await h.state.save(), true)
    assert.deepEqual(h.calls, [{ vectorBackend: 'milvus', milvusIndexType: 'flat' }])
    assert.equal(h.state.configuredVectorLabel, 'Milvus · 精确全量扫描（FLAT）')
    assert.equal(h.state.activeVectorLabel, 'MySQL · 全量扫描')
    assert.equal(h.state.summaryText, 'Milvus 待同步')
    assert.equal(h.state.canSync, true)
    assert.equal(h.syncs, 0)

    await Promise.all([h.state.syncVector(), h.state.syncVector()])
    assert.equal(h.syncs, 1)
    assert.equal(h.state.needsSync, false)
    assert.equal(h.state.activeVectorLabel, 'Milvus · 精确全量扫描（FLAT）')
    assert.match(h.messages.at(-1), /已有向量已同步到 Milvus/)

    h.state.values.milvusIndexType = 'ann'
    assert.equal(await h.state.save(), true)
    assert.deepEqual(h.calls.at(-1), { milvusIndexType: 'ann' })
    assert.equal(h.state.configuredVectorLabel, 'Milvus · 近似最近邻（ANN）')
    assert.equal(h.state.activeVectorLabel, 'MySQL · 全量扫描')
    assert.equal(h.state.needsSync, true)
  } finally { h.cleanup() }
})

test('Milvus connection failure reports the MySQL fallback separately from saved Flat settings', async () => {
  const h = mountPanel(false, {
    values: { vectorBackend: 'milvus', milvusIndexType: 'flat' },
    status: { annReady: true, milvusReady: false, milvusHealthy: false, activeVectorBackend: 'mysql', activeVectorSearchMode: 'flat' },
  })
  try {
    await h.state.load()
    assert.equal(h.state.configuredVectorLabel, 'Milvus · 精确全量扫描（FLAT）')
    assert.equal(h.state.activeVectorLabel, 'MySQL · 全量扫描')
    assert.equal(h.state.summaryText, 'Milvus 连接不可用')
    assert.equal(h.state.needsSync, false)
    assert.equal(h.state.canSync, false)
  } finally { h.cleanup() }
})

test('automatic index maintenance refreshes pending Milvus state when the index step completes', async () => {
  const h = mountPanel(true, { values: { vectorBackend: 'milvus', milvusIndexType: 'flat' } })
  try {
    await h.state.load()
    h.updateMaintenance({ running: true, pending: true, steps: [{ key: 'index', status: 'running' }] })
    await h.state.maintenanceLoader.refresh()
    assert.equal(h.state.canSync, false)
    const before = h.statusReads
    h.updateMaintenance({ running: true, pending: true, steps: [{ key: 'index', status: 'completed' }] }, true)
    await h.state.maintenanceLoader.refresh()
    await vue.nextTick()
    assert.equal(h.statusReads, before + 1)
    assert.equal(h.state.needsSync, false)
    assert.equal(h.state.activeVectorLabel, 'Milvus · 精确全量扫描（FLAT）')
    assert.equal(h.syncs, 0)
  } finally { h.cleanup() }
})

test('legacy Milvus status reports ANN readiness through the existing annReady field', async () => {
  const h = mountPanel(false, { values: { vectorBackend: 'milvus' }, status: { annReady: true }, legacy: true })
  try {
    await h.state.load()
    assert.equal(h.state.activeVectorLabel, 'Milvus · 近似最近邻（ANN）')
    assert.equal(h.state.needsSync, false)
  } finally { h.cleanup() }
})
