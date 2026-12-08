import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { compileScript, parse } from '@vue/compiler-sfc'
import * as vue from 'vue'
import { useUsagePages } from './useUsagePages.js'

const source = readFileSync(new URL('./ModelUsagePanel.vue', import.meta.url), 'utf8')
const { content } = compileScript(parse(source).descriptor, { id: 'model-usage-settings-test' })
const factory = new Function('modules', content
  .replace(/^import\s+([^\n]+)\s+from\s+['"]([^'"]+)['"]\s*;?\r?$/gm, (_, names, from) => `const ${names} = modules[${JSON.stringify(from)}]`)
  .replace('export default', 'return'))

function mountUsage() {
  const calls = [], operations = [], details = []
  const collect = list => (params, signal) => new Promise((resolve, reject) => list.push({ params, signal, resolve, reject }))
  const modelApi = {
    usage(days, signal) {
      return new Promise((resolve, reject) => calls.push({ days, signal, resolve, reject }))
    },
    usageOperations: collect(operations),
    usageCalls: collect(details),
  }
  const renderer = vue.createRenderer({
    createElement: tag => ({ tag }), createText: text => ({ text }), createComment: text => ({ text }),
    insert() {}, remove() {}, setText() {}, setElementText() {}, patchProp() {}, parentNode: () => null, nextSibling: () => null,
  })
  const panel = factory({ vue, '../api': { modelApi }, './useUsagePages.js': { useUsagePages } })
  panel.render = () => null
  const app = renderer.createApp(panel)
  app.mount({})
  return { calls, operations, details, state: app._instance.setupState, unmount: () => app.unmount() }
}

test('changing the reporting window cancels the old read and only shows the selected result', async () => {
  const h = mountUsage()
  try {
    assert.equal(h.calls[0].days, 7)
    h.state.days = 90
    await vue.nextTick()
    assert.equal(h.calls[0].signal.aborted, true)
    assert.equal(h.calls[1].days, 90)
    h.calls[1].resolve({ days: 90, rows: [{ model: 'synthetic-chat' }] })
    await vue.nextTick()
    h.calls[0].resolve({ days: 7, rows: [] })
    await vue.nextTick()
    assert.equal(h.state.report.days, 90)
    assert.equal(h.state.report.rows[0].model, 'synthetic-chat')
    assert.equal(h.state.loading, false)

    const refresh = h.state.refresh()
    h.calls[2].reject(new Error('合成的读取失败'))
    await refresh
    assert.equal(h.state.error, '合成的读取失败')
    assert.equal(h.state.report.days, 90)
  } finally { h.unmount() }
})

test('leaving settings aborts the read and unreported tokens remain distinct from a reported zero', () => {
  const h = mountUsage()
  try {
    assert.equal(h.state.tokenCount(0, 0), '—')
    assert.equal(h.state.tokenCount(0, 1), '0')
    assert.equal(h.state.unreported({ calls: 3, reportedCalls: 2 }), 1)
  } finally { h.unmount() }
  assert.equal(h.calls[0].signal.aborted, true)
})

test('DeepSeek expenses distinguish zero, missing amounts and charges below one cent', () => {
  const h = mountUsage()
  try {
    assert.equal(h.state.price({ calls: 2 }), '—')
    assert.equal(h.state.price({ pricedCalls: 0, costCny: 0 }), '—')
    assert.equal(h.state.price({ pricedCalls: 1, costCny: null }), '—')
    assert.equal(h.state.price({ pricedCalls: 1, costCny: 0 }), '¥0.00')
    assert.equal(h.state.price({ pricedCalls: 1, costCny: 0.00000002 }), '¥0.00000002')
    assert.equal(h.state.price({ pricedCalls: 2, costCny: 1234.005 }), '¥1,234.005')
  } finally { h.unmount() }
})

test('daily and exact operation selection drill into matching instances; clearing and changing range cancel obsolete reads', async () => {
  const h = mountUsage()
  const rows = [{ operation: '合成抽取', model: 'model-a', profile: '' }, { operation: '合成抽取', model: 'model-a', profile: '另一个档案' }]
  try {
    h.calls[0].resolve({ days: 7, rows, daily: [{ date: '2026-01-06', calls: 0 }, { date: '2026-01-07', calls: 3 }] })
    await vue.nextTick()
    assert.equal(h.operations.length, 0)
    h.state.view = 'daily'
    assert.deepEqual(h.state.rows.map(r => r.date), ['2026-01-07', '2026-01-06'])
    await h.state.drillDown(h.state.rows[0])
    assert.deepEqual(h.operations[0].params, { days: 7, date: '2026-01-07', limit: 20 })
    h.state.selectGroup(h.state.groupKey(rows[0]))
    await vue.nextTick()
    assert(h.operations[0].signal.aborted)
    assert.deepEqual(h.operations[1].params, { days: 7, date: '2026-01-07', operation: '合成抽取', model: 'model-a', profile: '', limit: 20 })
    h.state.view = 'summary'
    await vue.nextTick()
    await h.state.drillDown(rows[1])
    assert.deepEqual(h.operations[2].params, { days: 7, operation: '合成抽取', model: 'model-a', profile: '另一个档案', limit: 20 })
    h.state.clearFilters()
    await vue.nextTick()
    assert.deepEqual(h.operations[3].params, { days: 7, limit: 20 })
    h.state.days = 30
    await vue.nextTick()
    assert.deepEqual(h.operations[4].params, { days: 30, limit: 20 })
    h.operations[4].resolve({ rows: [{ operationId: 'new' }], nextBeforeId: null })
    h.operations[2].resolve({ rows: [{ operationId: 'stale' }], nextBeforeId: 12 })
    await vue.nextTick()
    assert.deepEqual(h.state.rows.map(row => row.operationId), ['new'])
  } finally { h.unmount() }
})

test('an expanded operation shows all its calls across days and models, with independent pages and cancellable retries', async () => {
  const h = mountUsage()
  try {
    h.state.view = 'instances'
    await vue.nextTick()
    h.operations[0].resolve({ rows: [{ operationId: 'one' }, { operationId: 'two' }], nextBeforeId: 42 })
    await vue.nextTick()
    h.state.toggleInstance('one')
    assert.deepEqual(h.details[0].params, { operationId: 'one', limit: 20 })
    h.state.toggleInstance('two')
    assert(h.details[0].signal.aborted)
    h.details[0].resolve({ rows: [{ id: 123 }], nextBeforeId: null })
    h.details[1].resolve({ rows: [{ id: 88, costCny: 0 }], nextBeforeId: 88 })
    await vue.nextTick()
    assert.equal(h.state.calls.page.rows[0].id, 88)
    assert.equal(h.state.callPrice(h.state.calls.page.rows[0]), '¥0.00')
    assert.equal(h.state.callPrice({ costCny: null }), '—')
    assert.equal(h.state.tokenCount(null, 1), '—')
    const pending = h.state.calls.next()
    assert.deepEqual(h.details[2].params, { operationId: 'two', limit: 20, beforeId: 88 })
    h.details[2].reject(new Error('合成分页错误'))
    await pending
    assert.equal(h.state.calls.page.error, '合成分页错误')
    assert.equal(h.state.calls.page.number, 1)
    assert.equal(h.state.calls.page.rows[0].id, 88)
    const retry = h.state.calls.retry()
    assert.deepEqual(h.details[3].params, h.details[2].params)
    h.details[3].resolve({ rows: [{ id: 9 }], nextBeforeId: null })
    await retry
    assert.equal(h.state.calls.page.number, 2)
    h.state.calls.previous()
    h.state.changeInstancePage('next')
    assert(h.details[4].signal.aborted)
    assert.equal(h.state.expandedId, null)
    assert.deepEqual(h.operations[1].params, { days: 7, beforeId: 42, limit: 20 })
    h.operations[1].resolve({ rows: [{ operationId: 'three' }], nextBeforeId: null })
    await vue.nextTick()
    assert.equal(h.state.instances.page.number, 2)
    h.state.changeInstancePage('previous')
    assert.deepEqual(h.operations[2].params, { days: 7, limit: 20 })
  } finally { h.unmount() }
  assert(h.operations.at(-1).signal.aborted)
})
