import { layoutDiagram, nodeBox } from './noteDiagramLayout.js'

const branches = ['#9473e8', '#687de5', '#4bbab7', '#ed925e', '#d66b91', '#5ca17a']

export function prepareDiagram(model) {
  if (model.kind !== 'mindmap') return layoutDiagram(model)
  const [root, ...children] = model.nodes
  return layoutDiagram({ ...model, nodes: [{ fontSize: 20, ...root }, ...children] })
}

// A branch shares a color down to its leaves. Only explicit overrides go into the source.
export function branchColors(model) {
  const colors = new Map()
  if (model.kind !== 'mindmap') return colors
  const children = new Map()
  for (const edge of model.edges) {
    if (!children.has(edge.from)) children.set(edge.from, [])
    children.get(edge.from).push(edge)
  }
  function visit(id, color) {
    children.get(id)?.forEach((edge, i) => {
      const next = edge.color || color || branches[i % branches.length]
      colors.set(edge.to, next)
      visit(edge.to, next)
    })
  }
  visit(model.nodes[0].id)
  return colors
}

function nextId(model, prefix) {
  const ids = new Set([...model.nodes, ...model.edges].map(item => item.id))
  let i = 1
  while (ids.has(prefix + i)) i++
  return prefix + i
}

export function connectNodes(model, from, to) {
  if (from === to || model.edges.some(edge => edge.from === from && edge.to === to)) return null
  if (model.kind === 'mindmap') {
    // Moving a branch onto one of its descendants would disconnect it from the root.
    const incoming = new Map(model.edges.map(edge => [edge.to, edge]))
    if (!incoming.has(to)) return null
    for (let id = from; id; id = incoming.get(id)?.from) if (id === to) return null
    return { ...model, edges: model.edges.map(edge => edge.to === to ? { ...edge, from } : edge) }
  }
  return { ...model, edges: [...model.edges, { id: nextId(model, 'e'), from, to, arrow: true }] }
}

export function removeItem(model, selection) {
  const { id, type } = selection
  const mind = model.kind === 'mindmap'
  if (type === 'edge') {
    if (mind) return model
    return { ...model, edges: model.edges.filter(edge => edge.id !== id) }
  }
  if (mind && id === model.nodes[0].id) return model
  const parent = model.edges.find(edge => edge.to === id)?.from
  return {
    ...model, nodes: model.nodes.filter(node => node.id !== id),
    edges: model.edges.filter(edge => edge.to !== id && (mind || edge.from !== id))
      .map(edge => edge.from === id ? { ...edge, from: parent } : edge),
  }
}

export function addNode(model, parentId, keepPositions) {
  const parent = model.nodes.find(node => node.id === parentId)
  const mind = model.kind === 'mindmap'
  const id = nextId(model, 'n')
  const node = { id, text: '新建节点', shape: mind ? 'underline' : 'round' }
  const edges = [...model.edges]
  if (parent) edges.push({ id: nextId(model, 'e'), from: parentId, to: id, arrow: !mind })
  const result = { ...model, edges, nodes: [...model.nodes, node] }
  if (!keepPositions) return layoutDiagram(result, true)
  const vertical = ['TD', 'BT'].includes(model.direction)
  const sign = ['RL', 'BT'].includes(model.direction) ? -1 : 1
  const { w, h } = nodeBox(node)
  const anchor = parent || model.nodes[0]
  const box = nodeBox(anchor)
  const siblings = model.nodes.map(n => ({ ...n, ...nodeBox(n) }))
  node.x = anchor.x + (!parent || vertical ? 0 : sign * ((w + box.w) / 2 + 96))
  node.y = anchor.y + (parent && vertical ? sign * ((h + box.h) / 2 + 64) : 0)
  while (siblings.some(n => Math.abs(n.x - node.x) < (w + n.w) / 2 + 16 && Math.abs(n.y - node.y) < (h + n.h) / 2 + 16)) {
    if (vertical) node.x += w + 32
    else node.y += h + 32
  }
  return result
}
