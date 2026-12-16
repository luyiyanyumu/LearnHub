import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { compileScript, parse } from '@vue/compiler-sfc'
import * as vue from 'vue'
import * as search from '../utils/markdownReaderSearch.js'
import * as highlight from '../utils/readerSearchHighlight.js'

function compile(name, modules) {
  const source = readFileSync(new URL(`./${name}.vue`, import.meta.url), 'utf8')
  const script = compileScript(parse(source).descriptor, { id: name, inlineTemplate: true }).content
  return new Function('modules', script
    .replace(/^import\s+([\s\S]*?)\s+from\s+['"]([^'"]+)['"]\s*;?\r?$/gm,
      (_, names, from) => `const ${names.replace(/\bas\b/g, ':')} = modules[${JSON.stringify(from)}]`)
    .replace('export default', 'return'))({ vue, ...modules })
}

const bar = compile('ReaderSearchBar', { '@element-plus/icons-vue': {} })
const original = compile('OriginalReaderSearch', { './ReaderSearchBar.vue': bar })
const markdown = compile('MarkdownReaderSearch', {
  './ReaderSearchBar.vue': bar, '../utils/markdownReaderSearch.js': search, '../utils/readerSearchHighlight.js': highlight,
})

function mount(t, component, props) {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const focus = []
  let input, status
  const renderer = vue.createRenderer({
    createElement: tag => ({ tag, closest: () => null }), createText: () => ({}), createComment: () => ({}),
    insert() {}, remove() {}, patchProp() {}, setText() {}, parentNode: () => null, nextSibling: () => null,
    setElementText(node, text) { if (node.tag === 'span') status = text },
  })
  const app = renderer.createApp(component, props)
  app.component('el-input', {
    inheritAttrs: false,
    setup(_, { attrs, expose }) {
      input = attrs
      expose({ focus: () => focus.push('focus'), select: () => focus.push(attrs.modelValue) })
      return () => null
    },
  })
  app.component('el-button-group', () => null)
  app.component('el-button', () => null)
  const { findText } = app.mount({})
  t.after(() => app.unmount())
  return {
    findText, focus, input, get status() { return status },
    async flush() { t.mock.timers.tick(120); await vue.nextTick(); await vue.nextTick() },
    key(key, shiftKey = false) { input.onKeydown({ key, shiftKey, preventDefault() {}, stopPropagation() {} }) },
  }
}

test('selected original text focuses search, reuses matching results and ignores slow older searches', async t => {
  const pending = Promise.withResolvers()
  const requests = [], visits = []
  const h = mount(t, original, { reader: {
    searchReady: true, clearOriginalSearch() {},
    searchOriginal(term, signal) {
      requests.push({ term, signal })
      return requests.length === 1 ? pending.promise : 3
    },
    showOriginalMatch(index, signal) { visits.push({ index, signal }) },
  } })
  await h.findText('旧词')
  await h.flush()
  await h.findText('  新词  ')
  assert.equal(requests[0].signal.aborted, true)
  await h.flush()
  assert.deepEqual(h.focus, ['focus', '旧词', 'focus', '新词'])
  h.key('Enter')
  pending.resolve(7)
  await h.flush()
  assert.equal(h.status, '2 / 3')
  await h.findText('新词')
  assert.equal(visits[1].signal.aborted, true)
  await h.flush()
  assert.equal(h.status, '1 / 3')
  h.key('Enter', true)
  assert.deepEqual(visits.map(v => v.index), [0, 1, 0, 2])
  assert.deepEqual(requests.map(r => r.term), ['旧词', '新词'])
  h.key('Escape')
  await h.flush()
  assert.equal(h.input.modelValue, '')
  assert.equal(visits.at(-1).signal.aborted, true)
})

for (const mode of ['preview', 'source']) {
  test(`Markdown ${mode} selection searches all sections and repeats from the first match`, async t => {
    const visits = []
    const parts = ['合成示例', 'C++', '再看 C++']
    const h = mount(t, markdown, {
      mode, artifact: { markdown: parts.join('') },
      sections: parts.map((text, i) => {
        const offset = parts.slice(0, i).join('').length
        return { offset, end: offset + text.length }
      }),
      preview: {
        searchSection: i => ({ nodeType: 3, data: parts[i] }),
        jumpToSearchMatch(i) { visits.push(i) },
      },
      openSourceSection(i) { visits.push(i) },
    })
    await h.findText('示例')
    await h.findText('C++')
    await h.flush()
    assert.deepEqual(h.focus, ['focus', '示例', 'focus', 'C++'])
    assert.equal(h.status, '1 / 2')
    h.key('Enter')
    await h.findText('C++')
    await h.flush()
    assert.equal(h.status, '1 / 2')
    assert.deepEqual(visits, [1, 2, 1])
  })
}
