import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { resolveObjectURL } from 'node:buffer'
import { parse, compileScript, compileTemplate } from '@vue/compiler-sfc'
import * as vue from 'vue'
import * as extractedMath from '../utils/extractedMath.js'
import * as extractedMarkdown from '../utils/extractedMarkdown.js'
import * as terminalCodeLanguages from '../utils/terminalCodeLanguages.js'

function compileFixture(filename) {
  const { descriptor } = parse(readFileSync(new URL(filename, import.meta.url), 'utf8'))
  const script = compileScript(descriptor, { id: 'extraction-review-test' })
  const build = new Function('modules', script.content
    .replace(/^import\s+([\s\S]*?)\s+from\s+['"]([^'"]+)['"]\s*;?\r?$/gm,
      (_, names, from) => `const ${names.trim()} = modules[${JSON.stringify(from)}]`)
    .replace('export default', 'return'))
  const render = new Function('Vue', compileTemplate({
    source: descriptor.template.content, filename, id: 'extraction-review-test',
    compilerOptions: { mode: 'function', prefixIdentifiers: true, bindingMetadata: script.bindings },
  }).code)(vue)
  return { build, render }
}
const fixture = compileFixture('./ExtractionBlockReview.vue')
const renderer = vue.createRenderer({
  createElement: () => ({}), createText: () => ({}), createComment: () => ({}),
  insert() {}, remove() {}, setText() {}, setElementText() {}, patchProp() {}, parentNode: () => null, nextSibling: () => null,
})

function setup(block, options = {}, buttons = null) {
  const events = []
  const props = vue.reactive({ block, originalUrls: [], ...options })
  const component = fixture.build({ vue, '../utils/extractedMath.js': extractedMath, '../utils/extractedMarkdown.js': extractedMarkdown,
    '../utils/terminalCodeLanguages.js': terminalCodeLanguages })
  component.render = buttons ? fixture.render : () => null
  const host = renderer.createApp({
    setup: () => () => vue.h(component, {
      ...props,
      onConfirm: payload => events.push(['confirm', payload]),
      onConfirmCode: payload => events.push(['confirm-code', payload]),
      onExclude: () => events.push(['exclude']),
      onKeepOriginal: () => events.push(['keep-original']),
      onInsertImage: payload => events.push(['insert-image', payload]),
      onOpenSource: () => events.push(['open-source']),
      onOpenMarkdown: () => events.push(['open-markdown']),
      onCloudReview: () => events.push(['cloud-review']),
    }),
  })
  if (buttons) {
    host.component('el-button', (attrs, { slots }) => {
      const label = slots.default().map(node => node.children).join('').trim()
      buttons.set(label, attrs.onClick)
      return vue.h('button', attrs, label)
    })
    for (const name of ['el-input', 'el-option', 'el-select', 'el-autocomplete', 'el-tag']) host.component(name, () => null)
  }
  host.mount({})
  const state = host._instance.subTree.component.setupState
  const image = (type, url) => state.onImageResult({ type, currentTarget: { getAttribute: () => url } })
  return { events, state, props, image, rendered: () => host._instance.subTree.component.subTree, close: () => host.unmount() }
}

test('the result heading identifies the displayed content type and leaves an empty result unlabelled', () => {
  for (const [block, label] of [
    [{ type: 'para', cleanText: '示例文字' }, '文字'],
    [{ type: 'code', cleanText: 'return count;' }, '代码'],
    [{ type: 'codeblock', cleanText: 'return count;' }, '代码'],
    [{ type: 'formula', latex: 'a+b' }, '公式'],
    [{ type: 'markdown', markdown: '**示例**' }, '格式化文字'],
    [{ type: 'table', cleanText: '| a |' }, '表格'],
    [{ type: 'para', cleanText: '' }, undefined],
  ]) {
    const { rendered, close } = setup({ page: 1, ...block }, {}, new Map())
    try {
      const heading = rendered().children[1].children.find(node => node.type === 'h5')
      const tag = heading.children.find(node => node.props?.effect === 'plain')
      assert.equal(tag?.children.default()[0].children, label)
    } finally { close() }
  }
})

test('evidence heading, image link and alternative text all use the source coordinate unit', () => {
  for (const [coordinateUnit, expected] of [['chapter', '第 4 节'], ['pt', '第 4 页'], [undefined, '第 4 页']]) {
    const { rendered, close } = setup({ page: 4, type: 'para', coordinateUnit }, {
      sourceLabel: '原图', originalUrls: ['/api/synthetic-image'],
    }, new Map())
    try {
      const column = rendered().children[0]
      const heading = column.children.find(node => node.type === 'h5')
      const link = column.children.find(node => node.type === 'a')
      assert.equal(heading.children.find(node => node.type === 'span').children, expected)
      assert.equal(link.props['aria-label'], `在新标签中打开${expected}原图`)
      assert.equal(link.children[0].props.alt, expected + '原图')
    } finally { close() }
  }
})

test('source and Markdown navigation follow their own targets and only source navigation unlocks comparison', () => {
  for (const options of [{}, { canOpenSource: false }, { canOpenMarkdown: true }, { canOpenMarkdown: true, canOpenSource: false }]) {
    const buttons = new Map()
    const { state, events, close } = setup({ type: 'para', page: 2, cleanText: '待核对的合成文字' }, options, buttons)
    try {
      assert.equal(buttons.has('打开结构化 MD'), !!options.canOpenMarkdown)
      assert.equal(buttons.has('打开原文'), options.canOpenSource !== false)
      if (options.canOpenMarkdown) {
        buttons.get('打开结构化 MD')()
        assert.deepEqual(events, [['open-markdown']])
        assert.equal(state.canCompare, false)
      }
      if (options.canOpenSource !== false) {
        buttons.get('打开原文')()
        assert.deepEqual(events.at(-1), ['open-source'])
        assert.equal(state.canCompare, true)
      }
    } finally { close() }
  }
})

test('publication formula forwards Markdown navigation independently of source and review decisions', async () => {
  const wrapper = compileFixture('./PublicationFormulaReview.vue')
  const review = { props: ['canOpenSource', 'canOpenMarkdown'], emits: ['open-source', 'open-markdown', 'confirm'], render: () => null }
  const component = wrapper.build({ vue, './ExtractionBlockReview.vue': review, '../utils/extractedMath.js': extractedMath })
  component.render = wrapper.render
  const options = vue.reactive({ canOpenSource: false })
  const events = []
  const host = renderer.createApp({ render: () => vue.h(component, {
    formula: { page: 3, latex: 'x' }, ...options,
    onOpenSource: () => events.push('source'), onOpenMarkdown: () => events.push('markdown'),
    onConfirmRecognition: result => events.push(result),
  }) })
  host.component('el-button', () => null)
  host.mount({})
  try {
    const child = host._instance.subTree.component.subTree.component
    assert.equal(child.props.canOpenSource, false)
    assert.equal(child.props.canOpenMarkdown, false)
    options.canOpenMarkdown = true
    await vue.nextTick()
    assert.equal(child.props.canOpenSource, false)
    assert.equal(child.props.canOpenMarkdown, true)
    child.emit('open-markdown')
    assert.deepEqual(events, ['markdown'])
    child.emit('confirm', { content: 'x+1' })
    assert.deepEqual(events, ['markdown', { content: 'x+1' }])
  } finally { host.unmount() }
})

test('an editable formula preview and its source button both open the crop editor', () => {
  const buttons = new Map()
  const { rendered, events, close } = setup({ type: 'formula', page: 5 }, {
    originalUrls: ['/api/synthetic-crop'], canAdjustCrop: true,
  }, buttons)
  try {
    const link = rendered().children[0].children.find(node => node.type === 'a')
    assert.equal(link.props['aria-label'], '打开第 5 页原文并调整截图')
    let prevented = false
    link.props.onClick({ preventDefault() { prevented = true } })
    buttons.get('打开原文并调整截图')()
    assert.equal(prevented, true)
    assert.deepEqual(events, [['open-source'], ['open-source']])
  } finally { close() }
})

test('a clipped source preview permits choosing either saved formula while a write still locks the controls', async () => {
  const wrapper = compileFixture('./PublicationFormulaReview.vue')
  const comparison = { inheritAttrs: false, props: ['disabled'], setup(props, { slots }) {
    return () => vue.h('div', slots.actions({ canCompare: false, disabled: props.disabled }))
  } }
  const component = wrapper.build({ vue, './ExtractionBlockReview.vue': comparison, '../utils/extractedMath.js': extractedMath })
  component.render = wrapper.render
  const locked = vue.ref(false), events = [], buttons = new Map()
  const host = renderer.createApp({ render: () => vue.h(component, {
    formula: { page: 5, latex: 'x+1', candidateLatex: 'x+2', canUsePublished: true, canUseCandidate: true },
    disabled: locked.value, onChoosePublished: () => events.push('published'), onChooseCandidate: () => events.push('candidate'),
  }) })
  host.component('el-button', (attrs, { slots }) => {
    const label = slots.default().map(node => node.children).join('').trim()
    buttons.set(label, attrs)
    return vue.h('button', attrs, label)
  })
  host.mount({})
  try {
    for (const label of ['沿用已发布公式', '采用当前公式']) {
      assert.equal(buttons.get(label).disabled, false)
      buttons.get(label).onClick()
    }
    assert.deepEqual(events, ['published', 'candidate'])
    locked.value = true
    await vue.nextTick()
    assert.equal(buttons.get('采用当前公式').disabled, true)
  } finally { host.unmount() }
})

test('rendered draft uses the canonical Markdown, updates formulas and drops stale responses without saving', async () => {
  let onPreview
  const nextPreview = () => new Promise(resolve => { onPreview = resolve })
  const previewDraft = (input, signal) => new Promise(resolve => onPreview({ input, signal, resolve }))
  const { state, events, close } = setup({ type: 'para', page: 1, cleanText: '旧识别 $n$' }, { previewDraft })
  try {
    const initial = nextPreview()
    await state.beginEdit()
    const stale = await initial
    assert.deepEqual(stale.input, {
      blockType: 'para', blockLevel: 0, inlineFormula: false, contentType: 'text', content: '旧识别 $n$',
    })
    const source = String.raw`设 $n$ 个点，集合 $S=\{\pi_1,\,\pi_2\}$，旁注 *原样*。`
    const updated = nextPreview()
    state.draftText = source
    const latest = await updated
    assert.equal(stale.signal.aborted, true)
    assert.equal(latest.input.content, source)
    latest.resolve({ markdown: source.replaceAll('*', '\\*') })
    await vue.nextTick()
    stale.resolve({ markdown: '旧的预览' })
    await vue.nextTick()
    assert.equal((state.draftPreview.html.match(/<math\b/g) || []).length, 2)
    assert.match(state.draftPreview.html, /\*原样\*/)
    assert.doesNotMatch(state.draftPreview.html, /旧的预览|<em>/)
    assert.equal(state.draftText, source)
    assert.deepEqual(events, [])
    await state.cancelEdit()
    assert.equal(state.draftPreview, null)
  } finally { close() }
})

test('image code candidates preserve indentation and confirm as code after checking the embedded raster', async () => {
  const code = 'if (ready) {\n    run();\n}'
  const { state, image, events, close } = setup({ type: 'code', page: 2, localImageScanReview: true,
    cleanText: code, markdown: '~~~c\n' + code + '\n~~~' }, { originalUrls: ['/api/synthetic-image'] })
  try {
    assert.deepEqual(state.typeOptions, { code: '图片内代码' })
    assert.equal(state.candidateText, code)
    state.confirm()
    assert.deepEqual(events, [])
    image('load', '/api/synthetic-image')
    state.confirm()
    assert.deepEqual(events, [['confirm', { contentType: 'code' }]])
    await state.beginEdit()
    assert.equal(state.draftType, 'code')
    assert.equal(state.draftLanguage, 'c')
  } finally { close() }
})

test('a failed crop falls back to evidence and keeps its loaded image when an unrelated row changes revision', async () => {
  const options = { originalUrls: ['/api/asset', '/api/crop?artifactRevision=old'], evidenceKey: 'same source and region' }
  const { state, events, image, props, close } = setup({ page: 3, type: 'para', cleanText: '合成待核对正文' }, options)
  try {
    state.confirm()
    assert.deepEqual(events, [])
    image('error', '/api/asset')
    assert.equal(state.originalUrl, '/api/crop?artifactRevision=old')
    image('load', '/api/crop?artifactRevision=old')
    state.confirm()
    assert.deepEqual(events, [['confirm', {}]])
    props.originalUrls = ['/api/asset', '/api/crop?artifactRevision=new']
    await vue.nextTick()
    assert.equal(state.originalUrl, '/api/crop?artifactRevision=old')
    assert.equal(state.originalHref, '/api/crop?artifactRevision=new')
    assert.equal(state.originalLoaded, true)
    props.evidenceKey = 'new region'
    await vue.nextTick()
    assert.equal(state.originalLoaded, false)
  } finally { close() }
})

test('formula evidence is lazy and only a complete loaded crop can start cloud review or be inserted', async () => {
  const requests = []
  const loadFormulaCrop = (url, signal) => new Promise(resolve => requests.push({ url, signal, resolve }))
  const { state, events, image, props, close } = setup({ page: 2, type: 'formula', latex: 'x+2' }, {
    formulaCropUrl: '/api/crop?artifactRevision=first', originalUrls: ['/api/saved'],
    insertImageUrl: '/api/crop?artifactRevision=first',
    evidenceKey: 'first formula region', loadFormulaCrop, cloudFormulaTarget: '合成服务 / 合成模型',
  })
  try {
    assert.equal(state.originalUrl, '', 'a saved old crop never hides the new request')
    assert.deepEqual(requests, [])
    state.formulaCropVisible = true
    await vue.nextTick()
    assert.equal(requests.length, 1)
    requests[0].resolve({ blob: new Blob(['synthetic crop'], { type: 'image/png' }), status: 'possible-clipping' })
    await vue.nextTick()
    const clippedUrl = state.originalUrl
    assert.match(clippedUrl, /^blob:/)
    assert.equal(state.originalHref, clippedUrl)
    image('load', clippedUrl)
    assert.equal(state.formulaCrop.status, 'possible-clipping')
    assert.equal(state.mayCloudReview, false)
    state.cloudReview()
    state.confirm()
    state.insertImage()
    assert.deepEqual(events, [])

    props.formulaCropUrl = '/api/crop?artifactRevision=second'
    props.insertImageUrl = props.formulaCropUrl
    props.evidenceKey = 'second formula region'
    await vue.nextTick()
    assert.equal(requests[0].signal.aborted, true)
    assert.equal(resolveObjectURL(clippedUrl), undefined)
    requests[1].resolve({ blob: new Blob(['synthetic repaired crop'], { type: 'image/png' }), status: 'complete' })
    await vue.nextTick()
    assert.equal(state.mayCloudReview, false, 'wait until the current crop is loaded')
    assert.equal(state.mayInsertImage, false)
    const repairedUrl = state.originalUrl
    image('load', repairedUrl)
    assert.equal(state.mayCloudReview, true)
    state.cloudReview()
    state.insertImage()
    assert.deepEqual(events, [['cloud-review']], 'older evidence without a crop revision can still be checked but cannot be inserted')

    const revision = 'a'.repeat(64)
    props.formulaCropUrl = '/api/crop?artifactRevision=third'
    props.insertImageUrl = props.formulaCropUrl
    props.evidenceKey = 'up-to-date formula region'
    await vue.nextTick()
    requests[2].resolve({ blob: new Blob(['synthetic current crop'], { type: 'image/png' }), status: 'complete', revision })
    await vue.nextTick()
    const currentUrl = state.originalUrl
    image('load', currentUrl)
    state.insertImage()
    assert.deepEqual(events, [['cloud-review'], ['insert-image', { cropRevision: revision }]])
    close()
    assert.equal(resolveObjectURL(currentUrl), undefined)
  } finally { if (!requests.at(-1)?.signal.aborted) close() }
})

test('inserting a non-formula image requires the verified region and rejects a full-page fallback', async () => {
  const area = '/api/crop?exact=true&artifactRevision=first'
  const fullPage = '/api/page-image'
  const { state, events, image, props, close } = setup({ page: 2, type: 'table' }, {
    originalUrls: [area, fullPage], evidenceKey: 'table area', insertImageUrl: area,
  })
  try {
    state.insertImage()
    image('error', area)
    image('load', fullPage)
    state.insertImage()
    assert.deepEqual(events, [])

    const nextArea = '/api/crop?exact=true&artifactRevision=second'
    props.originalUrls = [nextArea, fullPage]
    props.insertImageUrl = nextArea
    props.evidenceKey = 'updated table area'
    await vue.nextTick()
    image('load', nextArea)
    state.insertImage()
    assert.deepEqual(events, [['insert-image', {}]])
  } finally { close() }
})

test('a failed formula request can show its saved evidence but never sends that saved crop for cloud review', async () => {
  const { state, events, image, close } = setup({ type: 'formula', page: 3, latex: 'x' }, {
    formulaCropUrl: '/api/crop', originalUrls: ['/api/saved'], cloudFormulaTarget: '合成服务',
    loadFormulaCrop: async () => { throw new Error('合成错误') },
  })
  try {
    state.formulaCropVisible = true
    await vue.nextTick()
    await vue.nextTick()
    assert.equal(state.originalUrl, '/api/saved')
    image('load', '/api/saved')
    assert.equal(state.mayCloudReview, false)
    state.cloudReview()
    assert.deepEqual(events, [])
  } finally { close() }
})

test('source-page fallback supports reviewing a misclassified formula as literal code', async () => {
  const { state, events, close } = setup({ page: 11, type: 'formula', latexStatus: 'needs_review', latex: '\\frac{' })
  try {
    await state.beginEdit()
    state.draftType = 'code'
    state.draftLanguage = 'xml'
    state.draftText = '<?xml version="1.0"?>'
    state.confirm()
    assert.deepEqual(events, [])
    state.openSource()
    state.confirm()
    assert.deepEqual(events, [
      ['open-source'],
      ['confirm', { content: '<?xml version="1.0"?>', contentType: 'code', language: 'xml' }],
    ])
  } finally { close() }
})

test('an image-only block can keep its loaded original, and coverage failures allow no review writes', () => {
  const picture = setup({ type: 'figure', page: 2 }, { keepOriginal: true, originalUrls: ['/api/original'] })
  const incomplete = setup({ type: 'para', page: 4, cleanText: '合成截断内容' }, { readonly: true })
  try {
    picture.state.keep()
    assert.deepEqual(picture.events, [])
    picture.image('load', '/api/original')
    picture.state.keep()
    assert.deepEqual(picture.events, [['keep-original']])

    incomplete.state.openSource()
    incomplete.state.confirm()
    incomplete.state.exclude()
    assert.deepEqual(incomplete.events, [['open-source']])
  } finally { picture.close(); incomplete.close() }
})

const syntheticMethods = [
  { value: 'ocr', label: '本地 OCR', available: true },
  { value: 'deepseek_ocr', label: '云端 OCR', available: true },
  { value: 'vision', label: '多模态大模型', available: false },
]

test('a formula explains cloud review and only discloses extra recognition checks for the vision method', async () => {
  const { state, props, close } = setup({ type: 'formula', page: 3, latex: 'q+2' }, {
    originalUrls: ['/api/crop'], recognitionKey: 'synthetic revision', cloudFormulaTarget: '合成视觉模型',
    recognitionMethods: syntheticMethods.map(method => ({ ...method, available: true })), recognizeBlock: () => null,
  })
  try {
    assert.match(state.cloudFormulaReviewHint, /原文裁图和现有 LaTeX 发给 合成视觉模型.*一致时自动确认.*复杂公式.*渲染图.*最多重试 2 次.*费用.*由你确认/)
    await state.openRecognition()
    for (const method of ['ocr', 'deepseek_ocr']) {
      state.recognitionMethod = method
      assert.equal(state.formulaRecognitionHint, '')
    }
    state.recognitionMethod = 'vision'
    assert.match(state.formulaRecognitionHint, /仅对复杂公式额外核对.*原文裁图、LaTeX 和渲染图.*同一模型.*最多重试 2 次.*费用.*由你确认/)
    props.block = { type: 'para', page: 3, cleanText: '合成段落' }
    await vue.nextTick()
    assert.equal(state.formulaRecognitionHint, '')
  } finally { close() }
})

test('recognizing one crop uses the selected method and waits for explicit confirmation', async () => {
  const calls = []
  const { state, events, image, close } = setup({ type: 'para', page: 3, cleanText: '合成旧识别' }, {
    originalUrls: ['/api/crop'], recognitionKey: 'synthetic revision', recognitionMethods: syntheticMethods,
    async recognizeBlock(method) {
      calls.push(method)
      return { content: '```xml\n<synthetic/>\n```', contentType: 'code', method }
    },
  })
  try {
    image('load', '/api/crop')
    await state.openRecognition()
    state.recognitionMethod = 'vision'
    await state.startRecognition()
    assert.deepEqual(calls, [])
    state.recognitionMethod = 'deepseek_ocr'
    await state.startRecognition()
    assert.deepEqual(calls, ['deepseek_ocr'])
    assert.equal(state.candidateText, '合成旧识别')
    assert.equal(state.recognitionDraft, true)
    assert.equal(state.draftType, 'code')
    assert.equal(state.draftLanguage, 'xml')
    assert.equal(state.draftText, '<synthetic/>')
    assert.deepEqual(events, [])
    state.draftText = '<synthetic-corrected/>'
    state.confirm()
    assert.deepEqual(events, [['confirm', { content: '<synthetic-corrected/>', contentType: 'code', language: 'xml' }]])
  } finally { close() }
})

test('embedded image recognition requires a matching text or code result and permits editing or discarding before replacement', async () => {
  for (const type of ['text', 'code']) {
    const url = '/api/synthetic-embedded-image'
    const content = type === 'code' ? '  run_again();\n    finish();' : '合成图片新文字'
    const block = { page: 3, coordinateUnit: 'chapter', type: type === 'text' ? 'para' : type, localImageScanReview: true,
      cleanText: '原始识别', ...(type === 'code' && { markdown: '~~~c\nold();\n~~~' }) }
    let responseType = type === 'text' ? 'code' : 'text'
    const { state, events, image, close } = setup(block, {
      originalUrls: [url], recognitionKey: 'synthetic image identity', recognitionMethods: syntheticMethods,
      recognizeBlock: async method => ({ method, contentType: responseType, content }),
    })
    try {
      image('load', url)
      await state.openRecognition()
      state.recognitionMethod = 'ocr'
      await state.startRecognition()
      assert.match(state.recognitionError, /未得到可替换的图片/)
      assert.equal(state.editing, false)
      responseType = type
      await state.startRecognition()
      assert.equal(state.draftType, type)
      assert.equal(state.draftText, content)
      const original = state.candidateText
      await state.cancelEdit()
      assert.equal(state.candidateText, original)
      assert.deepEqual(events, [])
      await state.openRecognition()
      await state.startRecognition()
      state.draftText += type === 'code' ? '\n  verify();' : '（校正）'
      state.confirm()
      assert.deepEqual(events, [['confirm', { contentType: type, content: state.draftText, ...(type === 'code' && { language: 'c' }) }]])
    } finally { close() }
  }
})

test('the embedded-image OCR disclosure describes on-device processing only for a known local endpoint', async () => {
  const ocr = { value: 'ocr', label: '文字 OCR', available: true }
  const { state, props, close } = setup({ type: 'para', page: 1, localImageScanReview: true }, { recognitionMethods: [ocr] })
  try {
    state.recognitionMethod = 'ocr'
    assert.match(state.imageRecognitionHint, /提交给已配置的文字 OCR 服务/)
    for (const localEndpoint of [true, false]) {
      props.recognitionMethods = [{ ...ocr, localEndpoint }]
      await vue.nextTick()
      assert.equal(state.imageRecognitionHint, localEndpoint ? '使用本地 OCR 识别这张内嵌原图。' : '将这张内嵌原图提交给已配置的文字 OCR 服务。')
    }
  } finally { close() }
})

test('a mixed formula crop keeps prose and math together and requires the current rendered preview', async () => {
  let onPreview
  const nextPreview = () => new Promise(resolve => { onPreview = resolve })
  const previewDraft = input => new Promise(resolve => onPreview({ input, resolve }))
  const content = ['合成前文', '$$\nx_1^2\n$$', '合成后文'].join('\n\n')
  const { state, events, image, close } = setup({ type: 'formula', page: 3, latex: 'x_1' }, {
    originalUrls: ['/api/crop'], recognitionKey: 'synthetic formula crop', previewDraft,
    recognitionMethods: [{ value: 'vision', label: '多模态大模型', available: true }],
    async recognizeBlock(method) { return { method, contentType: 'markdown', content } },
  })
  try {
    image('load', '/api/crop')
    await state.openRecognition()
    state.recognitionMethod = 'vision'
    const initial = nextPreview()
    await state.startRecognition()
    assert.equal(state.draftType, 'markdown')
    assert.equal(state.draftText, content)
    state.confirm()
    assert.deepEqual(events, [])

    const preview = await initial
    assert.equal(preview.input.contentType, 'markdown')
    assert.equal(preview.input.content, content)
    preview.resolve({ markdown: content })
    await vue.nextTick()
    assert.match(state.draftPreview.html, /合成前文[\s\S]*<math\b[\s\S]*合成后文/)
    assert.equal(state.mayConfirm, true)

    const invalid = nextPreview()
    state.draftText = content.replace('x_1^2', '\\frac{')
    const invalidPreview = await invalid
    invalidPreview.resolve({ markdown: invalidPreview.input.content })
    await vue.nextTick()
    assert.ok(state.draftPreview.errors.length)
    state.confirm()
    assert.deepEqual(events, [])

    const updated = nextPreview()
    const corrected = content.replace('合成后文', '修正后的合成后文')
    state.draftText = corrected
    state.confirm()
    assert.deepEqual(events, [])
    const correctedPreview = await updated
    correctedPreview.resolve({ markdown: corrected })
    await vue.nextTick()
    state.confirm()
    assert.deepEqual(events, [['confirm', { content: corrected, contentType: 'markdown' }]])
  } finally { close() }
})

test('a pending publication formula rejects plain text and requires the rendered preview for LaTeX', async () => {
  let receivePreview
  let contentType = 'text'
  const latex = 'x^2 \\tag{4-1}'
  const { state, events, image, close } = setup({ type: 'formula', page: 4, latex: 'x' }, {
    formulaContentOnly: true, originalUrls: ['/api/crop'], recognitionKey: 'synthetic old and current revisions',
    recognitionMethods: [{ value: 'vision', label: '多模态大模型', available: true }],
    recognizeBlock: async method => ({ method, contentType, content: latex }),
    previewDraft: input => new Promise(resolve => receivePreview({ input, resolve })),
  })
  try {
    image('load', '/api/crop')
    await state.openRecognition()
    state.recognitionMethod = 'vision'
    await state.startRecognition()
    assert.match(state.recognitionError, /没有识别到可核对的公式/)
    assert.equal(state.editing, false)

    contentType = 'formula'
    const nextPreview = new Promise(resolve => { receivePreview = resolve })
    await state.startRecognition()
    assert.equal(state.draftType, 'formula')
    state.confirm()
    assert.deepEqual(events, [])
    const preview = await nextPreview
    assert.equal(preview.input.content, latex)
    preview.resolve({ markdown: `$$\n${latex}\n$$` })
    await vue.nextTick()
    assert.match(state.draftPreview.html, /<math\b/)
    state.confirm()
    assert.deepEqual(events, [['confirm', { content: latex, contentType: 'formula' }]])
  } finally { close() }
})

test('a pending publication formula previews multiple equations with their labels and confirms as Markdown', async () => {
  let receivePreview
  const content = ['合成目标', '$$\nf(x)=2x_1+x_2\n$$', '合成约束', '$$\ng(x)=x_1+3x_2\n$$'].join('\n\n')
  const { state, events, image, close } = setup({ type: 'formula', page: 4, latex: 'x' }, {
    formulaContentOnly: true, originalUrls: ['/api/crop'], recognitionKey: 'synthetic multi-formula publication crop',
    recognitionMethods: [{ value: 'vision', label: '多模态大模型', available: true }],
    recognizeBlock: async method => ({ method, contentType: 'markdown', content }),
    previewDraft: input => new Promise(resolve => receivePreview({ input, resolve })),
  })
  try {
    image('load', '/api/crop')
    await state.openRecognition()
    state.recognitionMethod = 'vision'
    const nextPreview = new Promise(resolve => { receivePreview = resolve })
    await state.startRecognition()
    assert.equal(state.draftType, 'markdown')
    assert.equal(state.draftText, content)
    state.confirm()
    assert.deepEqual(events, [])

    const preview = await nextPreview
    assert.equal(preview.input.contentType, 'markdown')
    assert.equal(preview.input.content, content)
    preview.resolve({ markdown: content })
    await vue.nextTick()
    assert.match(state.draftPreview.html, /合成目标[\s\S]*<math\b[\s\S]*合成约束[\s\S]*<math\b/)
    state.confirm()
    assert.deepEqual(events, [['confirm', { content, contentType: 'markdown' }]])
  } finally { close() }
})

test('manual publication code correction starts blank and preserves the source and literal code', async () => {
  let receivePreview
  const source = '/api/crop'
  const code = 'if sample > 0:\n    print(sample)'
  const markdown = `\`\`\`python\n${code}\n\`\`\``
  const { state, events, image, close } = setup({ type: 'formula', page: 4, latex: 'x' }, {
    formulaContentOnly: true, allowCodeCorrection: true, originalUrls: [source],
    previewDraft: input => new Promise(resolve => receivePreview({ input, resolve })),
  })
  try {
    image('load', source)
    await state.beginEdit()
    assert.equal(state.manualCodeCorrection, true)
    assert.equal(state.draftType, 'code')
    assert.equal(state.draftText, '')
    assert.equal(state.originalUrl, source)

    const nextPreview = new Promise(resolve => { receivePreview = resolve })
    state.draftLanguage = 'python'
    state.draftText = code
    state.confirm()
    assert.deepEqual(events, [])
    const preview = await nextPreview
    assert.deepEqual(preview.input, {
      blockType: 'formula', blockLevel: 0, inlineFormula: false, contentType: 'code', content: code, language: 'python',
    })
    preview.resolve({ markdown })
    await vue.nextTick()
    assert.match(state.draftPreview.html, /<pre>.*<code\b/s)
    state.confirm()
    assert.deepEqual(events, [['confirm-code', { content: code, contentType: 'code', language: 'python' }]])
  } finally { close() }
})

test('publication re-recognition returns literal code to the usual confirmation event', async () => {
  let receivePreview
  const code = String.raw`result = sample.replace("\\", "")`
  const markdown = `\`\`\`python\n${code}\n\`\`\``
  const { state, events, image, close } = setup({ type: 'formula', page: 4, latex: 'x' }, {
    formulaContentOnly: true, allowCodeCorrection: true, originalUrls: ['/api/crop'], recognitionKey: 'synthetic revisions',
    recognitionMethods: [{ value: 'vision', label: '多模态大模型', available: true }],
    recognizeBlock: async method => ({ method, contentType: 'code', content: markdown }),
    previewDraft: input => new Promise(resolve => receivePreview({ input, resolve })),
  })
  try {
    image('load', '/api/crop')
    await state.openRecognition()
    state.recognitionMethod = 'vision'
    const nextPreview = new Promise(resolve => { receivePreview = resolve })
    await state.startRecognition()
    assert.equal(state.manualCodeCorrection, false)
    assert.equal(state.draftType, 'code')
    assert.equal(state.draftText, code)
    assert.equal(state.draftLanguage, 'python')
    const preview = await nextPreview
    assert.equal(preview.input.content, code)
    preview.resolve({ markdown })
    await vue.nextTick()
    assert.match(state.draftPreview.html, /<pre>.*<code\b/s)
    state.confirm()
    assert.deepEqual(events, [['confirm', { content: code, contentType: 'code', language: 'python' }]])
  } finally { close() }
})

test('an untagged terminal draft detects a language once for preview and confirmation', async () => {
  const code = '#!/usr/bin/env bash\nprintf "%s\\n" "$HOME"'
  const requests = []
  let receivePreview
  const { state, events, image, close } = setup({ type: 'formula', page: 4, latex: 'x' }, {
    formulaContentOnly: true, allowCodeCorrection: true, originalUrls: ['/api/crop'],
    previewDraft: input => new Promise(resolve => {
      requests.push(input)
      receivePreview(resolve)
    }),
  })
  try {
    image('load', '/api/crop')
    await state.beginEdit()
    const nextPreview = new Promise(resolve => { receivePreview = resolve })
    state.draftText = '@echo off\necho %PATH%'
    await vue.nextTick()
    state.draftText = code
    assert.equal(state.draftLanguage, '')
    assert.equal(state.detectedLanguageLabel, 'Bash')
    state.confirm()
    assert.deepEqual(events, [])
    const finish = await nextPreview
    assert.deepEqual(requests, [{
      blockType: 'formula', blockLevel: 0, inlineFormula: false, contentType: 'code', content: code, language: 'bash',
    }])
    finish({ markdown: '```bash\n' + code + '\n```' })
    await vue.nextTick()
    state.confirm()
    assert.deepEqual(events, [['confirm-code', { content: code, contentType: 'code', language: 'bash' }]])
  } finally { close() }
})

test('manual language and ambiguous terminal drafts retain their intended language behavior', async () => {
  const { state, events, close } = setup({ type: 'formula', page: 4, latex: 'x' }, {
    formulaContentOnly: true, allowCodeCorrection: true,
  })
  try {
    await state.beginEdit()
    state.openSource()
    const powershell = 'Write-Output $env:HOME'
    state.draftText = powershell
    assert.equal(state.detectedLanguageLabel, 'PowerShell')
    state.draftLanguage = 'plaintext'
    assert.equal(state.detectedLanguageLabel, undefined)
    state.confirm()
    state.draftLanguage = ''
    state.draftText = 'echo hello'
    assert.equal(state.detectedLanguageLabel, undefined)
    state.confirm()
    assert.deepEqual(events, [
      ['open-source'],
      ['confirm-code', { content: powershell, contentType: 'code', language: 'plaintext' }],
      ['confirm-code', { content: 'echo hello', contentType: 'code' }],
    ])
  } finally { close() }
})

test('a failed recognition can be retried and a response from a stale revision is ignored', async () => {
  let resolveRetry
  const { state, events, props, close } = setup({ type: 'para', page: 3, cleanText: '合成旧识别' }, {
    recognitionKey: 'old revision', recognitionMethods: syntheticMethods,
    async recognizeBlock(method) {
      if (method === 'ocr') throw new Error('合成识别故障')
      return new Promise(resolve => { resolveRetry = resolve })
    },
  })
  try {
    await state.openRecognition()
    state.recognitionMethod = 'ocr'
    await state.startRecognition()
    assert.equal(state.recognitionError, '合成识别故障')
    assert.equal(state.recognitionOpen, true)
    state.recognitionMethod = 'deepseek_ocr'
    const retry = state.startRecognition()
    assert.equal(state.recognizing, true)
    props.recognitionKey = 'new revision'
    await vue.nextTick()
    resolveRetry({ content: '过期合成结果', contentType: 'text', method: 'deepseek_ocr' })
    await retry
    assert.equal(state.recognizing, false)
    assert.equal(state.recognitionOpen, false)
    assert.equal(state.editing, false)
    assert.deepEqual(events, [])
  } finally { close() }
})

test('a batch result remains a draft and survives a sibling review without saving outdated content', async () => {
  const batchCandidate = { content: '~~~xml\n<synthetic/>\n~~~', contentType: 'code', method: 'ocr' }
  const { state, props, image, events, close } = setup({ page: 3, type: 'para', cleanText: '合成旧识别' }, {
    originalUrls: ['/api/crop?artifactRevision=old'], evidenceKey: 'same crop', recognitionKey: 'old revision', batchCandidate,
  })
  try {
    image('load', '/api/crop?artifactRevision=old')
    assert.equal(state.editing, false)
    assert.deepEqual(events, [])
    await state.openBatchCandidate()
    assert.equal(state.draftText, '<synthetic/>')
    assert.equal(state.draftLanguage, 'xml')
    state.draftText = '<synthetic-corrected/>'
    props.recognitionKey = 'new revision'
    props.originalUrls = ['/api/crop?artifactRevision=new']
    props.batchCandidate = null
    await vue.nextTick()
    assert.equal(state.draftText, '<synthetic-corrected/>')
    state.confirm()
    assert.deepEqual(events, [])
    props.batchCandidate = { ...batchCandidate }
    await vue.nextTick()
    state.confirm()
    assert.deepEqual(events, [['confirm', { content: '<synthetic-corrected/>', contentType: 'code', language: 'xml' }]])
  } finally { close() }
})

test('only a crop revision change abandons an OCR draft while manual edits remain', async () => {
  const preview = { content: 'x+2', contentType: 'formula', method: 'ocr' }
  const { state, props, close } = setup({ type: 'formula', page: 1, latex: 'x+1', latexStatus: 'needs_review' }, { batchCandidate: preview })
  try {
    await state.openBatchCandidate()
    assert.equal(state.editing, true)
    props.manualCropRevision = 'new-crop'
    await vue.nextTick()
    assert.equal(state.editing, false)
    assert.equal(state.batchDraft, null)
    await state.beginEdit()
    state.draftText = 'x+3'
    props.manualCropRevision = 'adjusted-again'
    await vue.nextTick()
    assert.equal(state.editing, true)
    assert.equal(state.draftText, 'x+3')
  } finally { close() }
})
