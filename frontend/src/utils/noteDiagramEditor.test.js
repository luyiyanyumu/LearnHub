import test from 'node:test'
import assert from 'node:assert/strict'
import { DEFAULT_MINDMAP_SOURCE, DEFAULT_FLOWCHART_SOURCE } from './flowchart.js'
import { parseNoteDiagram, serializeNoteDiagram } from './noteDiagramCodec.js'
import { addNode, branchColors, connectNodes, prepareDiagram, removeItem } from './noteDiagramEditor.js'

const prepare = source => prepareDiagram(parseNoteDiagram(source))

test('the mind map starts with three separate branches, inherited ink and one editable title', () => {
  const map = prepare(DEFAULT_MINDMAP_SOURCE)
  const [root, a, b, c] = map.nodes
  assert.equal(root.fontSize, 20)
  assert.equal(a.shape, 'underline')
  assert.equal(new Set(branchColors(map).values()).size, 3)
  const next = addNode(map, a.id, false)
  assert.equal(map.nodes.length, 4)
  const child = next.nodes.at(-1)
  const colors = branchColors(next)
  assert.equal(colors.get(child.id), colors.get(a.id))
  assert.equal(connectNodes(next, child.id, a.id), null)
  assert.equal(connectNodes(next, child.id, root.id), null)
  assert.equal(connectNodes(next, a.id, child.id), null)
  const moved = connectNodes(next, b.id, child.id)
  assert.equal(branchColors(moved).get(child.id), colors.get(b.id))
  assert.equal(removeItem(next, {type:'node', id:root.id}), next)
  assert.equal(removeItem(next, {type:'edge', id:next.edges[0].id}), next)
  const result = removeItem(moved, {type:'node', id:b.id})
  assert.ok(result.edges.some(edge => edge.from === root.id && edge.to === child.id))
  assert.equal(result.nodes.length, 4)
  assert.ok(prepare(serializeNoteDiagram(result)).nodes.some(n => n.id === c.id))
})

test('new steps preserve manual coordinates, connections and undo snapshots', () => {
  const flow = prepare(DEFAULT_FLOWCHART_SOURCE)
  const snapshot = structuredClone(flow)
  const more = addNode(flow, 'A', true)
  const newId = more.nodes.at(-1).id
  assert.deepEqual(flow, snapshot)
  assert.deepEqual(more.nodes.slice(0,-1), flow.nodes)
  assert.notEqual(more.nodes.at(-1).x, flow.nodes[1].x)
  assert.equal(connectNodes(more, 'A', newId), null)
  assert.equal(connectNodes(more, newId, newId), null)
  const connected = connectNodes(more, newId, 'B')
  const final = removeItem(connected, { type: 'edge', id: connected.edges.at(-1).id })
  assert.deepEqual(final, more)
  assert.deepEqual(removeItem(connected, { type: 'node', id: newId }), flow)
  const roundTrip = prepare(serializeNoteDiagram(connected))
  assert.deepEqual(roundTrip.nodes.map(n => [n.id, n.x, n.y]), connected.nodes.map(n => [n.id, n.x, n.y]))
  assert.ok(roundTrip.edges.some(edge => edge.from === newId && edge.to === 'B'))
})
