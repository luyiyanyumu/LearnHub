import assert from 'node:assert/strict'
import test from 'node:test'
import domino from '@mixmark-io/domino'
import MarkdownIt from 'markdown-it'
import { calloutAttrs, calloutLabels, calloutOpener, normalizeCalloutTitle } from './callout.js'
import mdCallout from './mdCallout.js'
import mdDataLine from './mdDataLine.js'

const md = new MarkdownIt({ html: true }).use(mdCallout).use(mdDataLine)
const render = source => domino.createWindow(md.render(source)).document

test('callout type names and alias labels are accessible, with no custom title by default', () => {
  assert.deepEqual(calloutLabels, { tip: '提示', info: '说明', success: '成功', warning: '注意', danger: '警告' })
  const names = { ...calloutLabels, note: '说明', attention: '注意', error: '警告', custom_feature: '提示', constructor: '提示' }
  for (const [type, name] of Object.entries(names)) {
    const attrs = { class: 'md-callout md-callout-' + type, role: 'note', 'aria-label': name }
    assert.deepEqual(calloutAttrs(type, '   '), attrs)
    const node = render(':::' + type + '\n正文\n:::').querySelector('.md-callout')
    assert.ok(node)
    for (const [key, value] of Object.entries(attrs)) assert.equal(node.getAttribute(key), value)
    assert.equal(node.hasAttribute('data-callout-title'), false)
  }
})

test('callout titles are single-line plain text even with inline Markdown and attribute delimiters', () => {
  const title = '查看 **示例** & "说明" ><img src=x onerror="sample()">'
  const doc = render('前文\n\n:::warning ' + title + '\n正文 **加粗**\n:::\n\n后文')
  const node = doc.querySelector('.md-callout-warning')
  assert.equal(node.getAttribute('aria-label'), title)
  assert.equal(node.getAttribute('data-callout-title'), title)
  assert.equal(node.getAttribute('data-line'), '2')
  assert.equal(node.getAttribute('onerror'), null)
  assert.ok(!doc.querySelector('img'))
  assert.equal(node.textContent.trim(), '正文 加粗')
  assert.equal(node.querySelector('strong').textContent, '加粗')
  assert.equal(node.nextElementSibling.textContent, '后文')
})

test('legacy and custom syntaxes coexist, unsupported and unclosed forms stay literal', () => {
  const doc = render(':::tip\n第一条\n:::\n\n:::custom-name  自定义标题\n第二条\n:::\n\n:::tip 未闭合')
  assert.equal(doc.querySelectorAll('.md-callout').length, 2)
  assert.equal(doc.querySelector('.md-callout-custom-name').getAttribute('data-callout-title'), '自定义标题')
  assert.match(doc.body.textContent, /:::tip 未闭合/)
  assert.ok(!render(':::bad" onclick="test"\n内容\n:::').querySelector('.md-callout'))
  assert.ok(!render('~~~text\n:::tip 标题\n内容\n:::\n~~~').querySelector('.md-callout'))
})

test('serialization normalizes multiline input and does not invent a title', () => {
  assert.equal(normalizeCalloutTitle(' \n第一行\r\n:::\u2028第二行 '), '第一行 ::: 第二行')
  assert.equal(calloutOpener('warning', ' \n '), ':::warning')
  assert.equal(calloutOpener('tip', '提示'), ':::tip 提示')
  assert.equal(calloutOpener('tip\n:::', '第一行\n:::danger'), ':::tip 第一行 :::danger')
  assert.equal(calloutAttrs('bad" onclick="sample()', '').class, 'md-callout md-callout-tip')
})
