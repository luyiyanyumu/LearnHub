import test from 'node:test'
import assert from 'node:assert/strict'
import { diagramBounds, edgePath, layoutDiagram, nodeBox } from './noteDiagramLayout.js'

function graph(ids, pairs, kind = 'flowchart') {
  return {
    kind,
    nodes: [...ids].map(id => ({ id, text: id })),
    edges: pairs.split(' ').map(([from, to], i) => ({ id: 'e' + i, from, to })),
  }
}

function points(edge, model) {
  const { d } = edgePath(edge, model)
  return d.split(/\s+/).filter(part => part.includes(',')).map(p => p.split(',').map(Number))
}

function separated(nodes) {
  for (const [i, a] of nodes.entries()) {
    for (const b of nodes.slice(i + 1)) {
      const boxA = nodeBox(a), boxB = nodeBox(b)
      assert.ok(Math.abs(a.x - b.x) > (boxA.w + boxB.w) / 2 ||
        Math.abs(a.y - b.y) > (boxA.h + boxB.h) / 2, a.id + ' overlaps ' + b.id)
    }
  }
}

test('the default decision loop returns on the outside of the process column', () => {
  const input = graph('ABCD', 'AB BC CD CB')
  input.nodes.forEach((n, i) => {
    n.text = ['开始', '处理步骤', '是否完成？', '结束'][i]
    n.shape = ['pill', 'rect', 'diamond', 'pill'][i]
  })
  input.edges[2].text = '是'
  input.edges[3].text = '否'
  const model = layoutDiagram(input)
  const [a, b, c, d] = model.nodes
  assert.ok(a.y < b.y && b.y < c.y && c.y < d.y)
  assert.ok(model.nodes.every(n => n.x === a.x))
  const [first, , , last] = points(model.edges[3], model)
  assert.deepEqual(first, [c.x + nodeBox(c).w / 2, c.y])
  assert.deepEqual(last, [b.x + nodeBox(b).w / 2, b.y])
  const no = edgePath(model.edges[3], model), yes = edgePath(model.edges[2], model)
  assert.ok(no.x > first[0] && no.y > b.y && no.y < c.y)
  assert.ok(yes.x === c.x && yes.y > c.y && yes.y < d.y)
  const bounds = diagramBounds(model)
  assert.ok(bounds.x + bounds.width > no.x)
  separated(model.nodes)
})

test('mind map branches meet the underline, with symmetric curves and a level middle arm', () => {
  const model = layoutDiagram(graph('ABCD', 'AB AC AD', 'mindmap'))
  const [root, a, b, c] = model.nodes
  assert.equal(a.x - root.x, 240)
  assert.equal(b.y - a.y, 78)
  assert.equal(c.y - b.y, 78)
  assert.equal(b.y + nodeBox(b).h / 2, root.y)
  for (const [i, edge] of model.edges.entries()) {
    const target = model.nodes[i + 1], box = nodeBox(target)
    assert.match(edgePath(edge, model).d, / C /)
    const [start, p, q, end] = points(edge, model)
    assert.equal(start[1], p[1])
    assert.equal(q[1], end[1])
    assert.deepEqual(end, [target.x - box.w / 2, target.y + box.h / 2])
  }
})

test('uneven subtrees reserve space for all descendants in every direction', () => {
  const input = graph('ABCDEFGHIJ', 'AB AC BD BE BF CG CH GI GJ', 'mindmap')
  input.nodes[3].text = '分支内容\n'.repeat(6)
  input.nodes[4].fontSize = 30
  input.nodes[4].text = '第二个长标题'
  for (const direction of ['LR', 'RL', 'TD', 'BT']) {
    const model = layoutDiagram({ ...input, direction })
    separated(model.nodes)
    const axis = ['LR', 'RL'].includes(direction) ? 'x' : 'y'
    const sign = ['LR', 'TD'].includes(direction) ? 1 : -1
    for (const edge of model.edges) {
      const from = model.nodes.find(n => n.id === edge.from), to = model.nodes.find(n => n.id === edge.to)
      assert.ok(sign * (to[axis] - from[axis]) > 0)
    }
  }
})

test('flowchart joins, shortcuts, cycles, disconnected and isolated nodes have stable positions', () => {
  const source = graph('ABCDEFGHI', 'AD AB AC BD CD DE EA FG GH HF')
  for (const direction of ['TD', 'BT', 'LR', 'RL']) {
    const model = layoutDiagram({ ...source, direction })
    assert.deepEqual(layoutDiagram(model, true), model)
    separated(model.nodes)
    const [a, b, c, d, e] = model.nodes
    const axis = ['LR', 'RL'].includes(direction) ? 'x' : 'y'
    assert.equal(b[axis], c[axis])
    assert.ok((a[axis] - b[axis]) * (d[axis] - b[axis]) < 0)
    assert.ok((b[axis] - d[axis]) * (e[axis] - d[axis]) < 0)
    assert.ok(Object.values(diagramBounds(model)).every(Number.isFinite))
  }
})

test('manual positions, including zero, survive unless a reflow is requested', () => {
  const input = graph('ABC', 'AB BC')
  Object.assign(input.nodes[0], { x: 0, y: -120, fill: '#123456', bold: true })
  input.nodes[1].x = 390
  Object.assign(input.edges[0], { style: 'curve', dashed: true })
  const original = structuredClone(input)
  const laidOut = layoutDiagram(input)
  assert.deepEqual(input, original)
  assert.notEqual(laidOut.edges[0], input.edges[0])
  assert.deepEqual(laidOut.edges, input.edges)
  assert.deepEqual(laidOut.nodes[0], input.nodes[0])
  assert.equal(laidOut.nodes[1].x, 390)
  assert.ok(Number.isFinite(laidOut.nodes[1].y))
  const reflow = layoutDiagram(laidOut, true)
  assert.equal(reflow.nodes[0].x, reflow.nodes[1].x)
  assert.equal(reflow.nodes[0].fill, '#123456')
})

test('node boxes wrap mixed scripts and long words while preserving explicit newlines', () => {
  const text = '测试 ABCDEFG '.repeat(6) + 'Q'.repeat(60) + '📖'
  for (const shape of ['rect', 'round', 'underline', 'ellipse', 'diamond', 'pill']) {
    const box = nodeBox({ text, shape })
    assert.ok(box.lines.length > 2)
    assert.equal(box.lines.join(''), text)
    assert.ok(box.h > box.lines.length * box.lineHeight)
    assert.ok(box.w > 0)
  }
  assert.deepEqual(nodeBox({ text: '甲\r\n\n乙' }).lines, ['甲', '', '乙'])
  assert.ok(nodeBox({ text: 'A', fontSize: 24 }).lineHeight > nodeBox({ text: 'A' }).lineHeight)
})

test('diagonal lines stop at the diamond and ellipse, and paired lines have separate labels', () => {
  const model = graph('AB', 'AB')
  const [a, b] = model.nodes
  Object.assign(a, { x: -25, y: 10, shape: 'diamond' })
  Object.assign(b, { x: 200, y: -90, shape: 'ellipse' })
  const line = { ...model.edges[0], style: 'line' }
  const [[x, y], [u, v]] = points(line, model)
  const boxA = nodeBox(a), boxB = nodeBox(b)
  assert.ok(Math.abs(Math.abs(x - a.x) / boxA.w + Math.abs(y - a.y) / boxA.h - 0.5) < 1e-8)
  assert.ok(Math.abs(Math.hypot((u - b.x) / boxB.w, (v - b.y) / boxB.h) - 0.5) < 1e-8)
  const back = { from: 'B', to: 'A', style: 'line' }
  model.edges.push(back)
  assert.notEqual(edgePath(line, model).y, edgePath(back, model).y)
})

test('dragging to the same row switches ports, and fitting includes a self-loop and its label', () => {
  const model = graph('AB', 'AB AA')
  const [a, b] = model.nodes
  Object.assign(a, { x: 0, y: 1 })
  Object.assign(b, { x: 210, y: 0 })
  const [edge, loop] = model.edges
  assert.deepEqual(points(edge, model).at(-1), [b.x - nodeBox(b).w / 2, b.y])
  loop.text = '重新尝试'.repeat(8)
  const label = edgePath(loop, model), box = diagramBounds(model)
  assert.ok(box.x <= label.x - 200 && box.x + box.width >= label.x + 200)
  assert.ok(box.y < label.y)
  assert.equal(edgePath({ from: 'A', to: '?' }, model).d, '')
  assert.ok(diagramBounds({ nodes: [], edges: [] }).width > 0)
})
