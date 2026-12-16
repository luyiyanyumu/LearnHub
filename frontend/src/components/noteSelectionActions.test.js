import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { parse, compileScript } from '@vue/compiler-sfc'
import * as vue from 'vue'
import { speechLocale } from '../utils/readerSpeech.js'
import * as actions from '../utils/noteSelectionActions.js'

const source = readFileSync(new URL('./NoteSelectionActions.vue', import.meta.url), 'utf8')
const compiled = compileScript(parse(source).descriptor, { id: 'selection-actions' }).content
  .replace(/^import [^'"]* from '[^']+'\r?\n/gm, '').replace('export default', 'return')

function harness(action, options = {}) {
  const calls = [], events = [], saved = [], audio = []
  const scope = vue.effectScope()
  let mounted, unmounted
  const props = vue.reactive({ action, text: '示例选文', canReplace: true, ...options })
  const bindings = {
    ref: vue.ref, computed: vue.computed, watch: vue.watch, ...actions, speechLocale,
    onMounted: fn => { mounted = fn }, onBeforeUnmount: fn => { unmounted = fn },
    aiApi: { noteSelection: (data, signal) => new Promise((resolve, reject) => calls.push({ data, signal, resolve, reject })) },
    quickRefApi: { add: async payload => saved.push(payload) },
    ElMessage: { success() {} },
    createReaderSpeech: () => ({
      play: (text, lang) => audio.push({ text, lang }), stop: () => audio.push('stop'),
    }),
  }
  const component = new Function(...Object.keys(bindings), compiled)(...Object.values(bindings))
  const ui = scope.run(() => component.setup(props, { expose() {}, emit(...args) { events.push(args) } }))
  mounted()
  return {
    ui, calls, events, saved, audio,
    dispose() { unmounted(); scope.stop() },
  }
}

test('selection actions send only the selected text and wait for confirmation to replace it', async () => {
  const h = harness('polish')
  try {
    assert.deepEqual(h.calls[0].data, { action: 'polish', text: '示例选文' })
    h.ui.replace()
    h.calls[0].resolve({ content: '模型建议', model: 'test' })
    await vue.nextTick()
    assert.equal(h.ui.output.value, '模型建议')
    assert.deepEqual(h.events, [])
    h.ui.output.value = '手动修改'
    h.ui.replace()
    assert.deepEqual(h.events, [['replace', '手动修改']])
  } finally { h.dispose() }
})

test('unsafe selections and explanations are copy-only, with no raw HTML or external content in previews', async () => {
  for (const action of ['shorten', 'explain']) {
    const h = harness(action, { canReplace: action === 'explain' })
    try {
      h.calls[0].resolve({ content: '**示例** $x^2$ <script>alert()</script> ![图](https://example.invalid/test)' })
      await vue.nextTick()
      h.ui.replace()
      assert.deepEqual(h.events, [])
      assert.match(h.ui.outputHtml.value, /<strong>示例<\/strong>/)
      assert.match(h.ui.outputHtml.value, /class="katex"/)
      assert.doesNotMatch(h.ui.outputHtml.value, /<(?:img|script)\b/i)
    } finally { h.dispose() }
  }
})

test('changing translation language or leaving the note discards late responses even when abort is ignored', async () => {
  const h = harness('translate')
  try {
    assert.equal(h.calls[0].data.targetLang, 'English')
    h.ui.language.value = '日本語'
    h.ui.run()
    assert.equal(h.calls[0].signal.aborted, true)
    assert.equal(h.calls[1].data.targetLang, '日本語')
    h.calls[1].resolve({ content: '新译文' })
    h.calls[0].resolve({ content: '旧译文' })
    await vue.nextTick()
    assert.equal(h.ui.output.value, '新译文')
    h.ui.speak('output')
    assert.deepEqual(h.audio.at(-1), { text: '新译文', lang: '日本語' })
    h.ui.run()
  } finally { h.dispose() }
  assert.equal(h.calls[2].signal.aborted, true)
  h.calls[2].reject(new Error('已失效的错误'))
  await vue.nextTick()
  assert.equal(h.ui.state.value.error, undefined)
  assert.deepEqual(h.events, [])
})

test('card generation is a preview until explicit save, which cannot be submitted twice', async () => {
  const h = harness('quickRef')
  try {
    h.calls[0].resolve({ title: '标题', content: '* 内容' })
    await vue.nextTick()
    assert.deepEqual(h.saved, [])
    h.ui.title.value = '新标题'
    h.ui.output.value = '- 新内容'
    await Promise.all([h.ui.saveCard(), h.ui.saveCard()])
    assert.deepEqual(h.saved, [{ title: '新标题', content: '- 新内容', categoryId: null }])
    assert.deepEqual(h.events, [['close']])
  } finally { h.dispose() }
})

test('speech is local and stops on close, oversized selections never reach a model', () => {
  const h = harness('speak')
  assert.deepEqual(h.audio.at(-1), { text: '示例选文', lang: undefined })
  h.ui.close()
  assert.equal(h.audio.at(-1), 'stop')
  assert.deepEqual(h.calls, [])
  h.dispose()
  const long = harness('expand', { text: '字'.repeat(actions.selectionLimit + 1) })
  assert.equal(long.calls.length, 0)
  assert.match(long.ui.state.value.error, /缩小选区/)
  long.dispose()
})
