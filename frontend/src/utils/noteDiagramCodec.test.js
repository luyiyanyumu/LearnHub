import assert from 'node:assert/strict'
import test from 'node:test'
import { DEFAULT_FLOWCHART_SOURCE } from './flowchart.js'
import { noteDiagramKind, parseNoteDiagram as parse, serializeNoteDiagram as save } from './noteDiagramCodec.js'

test('current insertion template keeps its branch labels, shapes and return path', () => {
  const model = parse(DEFAULT_FLOWCHART_SOURCE)
  assert.equal(noteDiagramKind(DEFAULT_FLOWCHART_SOURCE), 'flowchart')
  assert.deepEqual(model.nodes.map(n => [n.text, n.shape]), [
    ['开始', 'pill'], ['处理步骤', 'rect'], ['是否完成？', 'diamond'], ['结束', 'pill'],
  ])
  assert.deepEqual(model.edges.map(e => [e.from, e.to, e.text]), [
    ['A', 'B', undefined], ['B', 'C', undefined], ['C', 'D', '是'], ['C', 'B', '否'],
  ])
  assert.deepEqual(parse(save(model)), model)
})

test('direction, chained arrows, dashed lines, labels and later definitions', () => {
  for (const direction of ['TD', 'TB', 'LR', 'RL', 'BT']) {
    const model = parse('graph ' + direction + '; 开始--是-->B --- C -.->|可选| D -.- E; B(中间); E((终点))')
    assert.equal(model.direction, direction === 'TB' ? 'TD' : direction)
    assert.deepEqual(model.nodes.map(n => n.text), ['开始', '中间', 'C', 'D', '终点'])
    assert.deepEqual(model.edges.map(e => [e.text, e.dashed, e.arrow]), [
      ['是', false, true], [undefined, false, false], ['可选', true, true], [undefined, true, false],
    ])
    assert.deepEqual(parse(save(model)), model)
  }
})

test('editing Mermaid labels and rearranging lines keeps positions and edge styles by ID', () => {
  const model = parse(DEFAULT_FLOWCHART_SOURCE)
  Object.assign(model.nodes[0], { x: -3.5, y: 0, color: '#111111', fill: '#ABCDEF', stroke: '#555555', fontSize: 22, bold: true })
  Object.assign(model.edges[2], { color: '#565656', width: 3.5, style: 'curve', arrow: false, dashed: true })
  const source = save(model)
  assert.deepEqual(parse(source), model)
  assert.equal(source.match(/^%% learnhub-diagram-v1 /gm).length, 1)
  const lines = source.replace('开始', '准备').replace('是"', '通过"').split('\n')
  const reordered = [lines[0], ...lines.slice(1, -1).reverse(), lines.at(-1)].join('\r\n')
  const edited = parse(reordered)
  assert.deepEqual(edited.nodes.find(n => n.id === 'A'), { ...model.nodes[0], text: '准备' })
  assert.deepEqual(edited.edges.find(e => e.id === 'e3'), { ...model.edges[2], text: '通过' })
})

test('mindmap assigns unique IDs to equal labels and keeps each edited branch with its parent', () => {
  const source = 'mindmap\n  root(思维导图)\n    新建节点\n      n1[层级]\n    新建节点\n    新建节点'
  assert.equal(noteDiagramKind(source), 'mindmap')
  const model = parse(source)
  assert.equal(model.direction, 'LR')
  assert.equal(model.nodes[1].shape, undefined)
  assert.equal(new Set(model.nodes.map(n => n.id)).size, 5)
  const [root, first, sub, second, third] = model.nodes
  assert.deepEqual(model.edges.map(e => [e.from, e.to]), [
    [root.id, first.id], [first.id, sub.id], [root.id, second.id], [root.id, third.id],
  ])
  model.direction = 'RL'
  Object.assign(first, { shape: 'underline', x: 0, y: -12, bold: false })
  Object.assign(second, { shape: 'diamond' })
  Object.assign(third, { shape: 'pill' })
  Object.assign(model.edges[1], { color: '#234567', style: 'line', width: 2, dashed: true, arrow: true, text: '分支“乙”' })
  const saved = save(model)
  assert.deepEqual(parse(saved), model)
  const [toFirst, toSub, toSecond, toThird] = model.edges
  assert.equal(save({ ...model, edges: [toFirst, toSecond, toThird, toSub] }), saved)
  const updated = parse(saved.replace('层级', '新层级'))
  assert.deepEqual(updated.edges, model.edges)
  assert.deepEqual(updated.nodes[2], { ...sub, text: '新层级' })
  // Move the entire first subtree below the other two; same visible labels, different IDs.
  const [head, center, a, child, b, c, meta] = saved.split('\n')
  const reordered = parse([head, center, b, c, a, child, meta].join('\n'))
  assert.deepEqual(reordered.nodes, [root, second, third, first, sub])
  assert.deepEqual(reordered.edges.at(-1), model.edges[1])
})

test('literal punctuation, line breaks and attempted directives cannot inject Mermaid or close a code fence', () => {
  const text = '中文😀 "引号" #34; ; | [分支] (子) {判断} <b> & \\ < 3\n"] --> E\n%%{init: {}}%%\n' + '\x60'.repeat(3)
  for (const source of ['flowchart LR\n A --> B', 'mindmap\n  主题\n    分支']) {
    const model = parse(source)
    model.nodes[1].text = text
    Object.assign(model.edges[0], { style: 'curve', text })
    const saved = save(model)
    assert.doesNotMatch(saved, /%%\{|<b>|\x60\x60\x60|\n"\]/)
    assert.deepEqual(parse(saved), model)
  }
})

test('refuses unsupported, ambiguous or malformed input instead of silently dropping parts', () => {
  assert.equal(noteDiagramKind('sequenceDiagram'), 'other')
  for (const input of [
    null, '', 'flowchart TD', 'sequenceDiagram\n  A->>B: hello', 'graph XX\n A',
    'mindmap\n  一\n  二', 'mindmap\n A\n    B\n   C', 'mindmap\n  A\n    ::icon(fa fa-book)',
    'mindmap\n  r(主题)\n    x(一)\n    x(二)', 'mindmap\n  A\n    B:::red',
    ...[
      'A -->', 'A ==> B', 'A === B', 'A --o B', 'A ---xB', 'A -.->', 'A --> A',
      'A --> B\n A --> B', 'A --> B\n click A "https://example.invalid"', 'A[甲]\n A[乙]',
      'A["未结束]', 'A[[子程序]]', 'A[(数据库)]', 'A --> B & C', 'A{{特殊形状}}',
      'subgraph g\n A --> B\n end', 'A[文本]:::green', 'A\n style A fill:red',
      'A\n %% 需要保留的注释', 'A\n %% learnhub-diagram-v1 invalid',
      'A\n %% learnhub-diagram-v1 {"n":{"A":{"f":"red"}}}',
      'A\n %% learnhub-diagram-v1 {"n":{"A":{"x":1e500}}}',
      'A\n %% learnhub-diagram-v1 {"n":{"A":{"__proto__":{"x":12}}}}',
      'A\n %% learnhub-diagram-v1 {"e":{"e1":{"l":"invalid"}}}',
      'A\n %% learnhub-diagram-v1 {"n":{"A":{"text":"注入覆盖"}}}',
    ].map(body => 'flowchart TD\n ' + body),
  ]) assert.equal(parse(input), null, String(input))
})

test('writing checks topology, coordinates, style values and source length', () => {
  const model = parse('mindmap\n  中心\n    甲\n    乙')
  for (const attrs of [
    { id: 'A --> X' }, { shape: 'constructor' }, { text: ' ' }, { text: 'X'.repeat(2001) },
    { x: Infinity }, { y: NaN }, { fill: 'red' }, { fontSize: 1000 },
  ]) assert.throws(() => save({ ...model, nodes: [{ ...model.nodes[0], ...attrs }, ...model.nodes.slice(1)] }))
  const [a, b] = model.edges
  assert.throws(() => save({ ...model, edges: [a] }))
  assert.throws(() => save({ ...model, edges: [{ ...a, from: b.to }, { ...b, from: a.to }] }))
  assert.throws(() => save({ ...model, edges: [a, { ...b, to: a.to }] }))
  assert.throws(() => save({ ...model, edges: [a, { ...b, id: a.id }] }))
  assert.throws(() => save({ ...model, edges: [a, { ...b, width: -1 }] }))
  assert.throws(() => save({ ...model, edges: [a, { ...b, arrow: 'yes' }] }))
  const large = parse('flowchart LR\n ' + Array.from({ length: 32 }, (_, i) => 'n' + i).join(' --> '))
  for (const node of large.nodes) node.text = '一'.repeat(1000)
  assert.throws(() => save(large), /30000/)
})
