const horizontal = model => ['LR', 'RL'].includes(model.direction || (model.kind === 'mindmap' ? 'LR' : 'TD'))
const reversed = model => ['RL', 'BT'].includes(model.direction)

// Approximate common UI fonts in ems, without depending on DOM measurement or loaded fonts.
function textWidth(text, size) {
  let width = 0
  for (const c of text) {
    if (/[\s.,:;!|ilI']/.test(c)) width += 0.34
    else if (/[MWmw@%]/.test(c)) width += 0.92
    else if (/\p{Mark}/u.test(c)) continue
    else width += c < '\x80' ? 0.62 : 1
  }
  return width * size
}

export function nodeBox(node) {
  const font = node.fontSize || 16
  const lineHeight = Math.ceil(font * 1.35)
  const size = font * (node.bold ? 1.04 : 1)
  const lines = []
  let width = 0
  for (const row of String(node.text ?? '').split(/\r\n?|\n/)) {
    let line = '', used = 0
    const append = (word, w) => {
      if (line && used + w > 224) {
        lines.push(line)
        line = ''
        used = 0
      }
      line += word
      used += w
      width = Math.max(width, used)
    }
    for (const word of row.match(/[a-zA-Z0-9_]+|./gsu) || []) {
      const w = textWidth(word, size)
      if (w <= 224) append(word, w)
      else for (const c of word) append(c, textWidth(c, size))
    }
    lines.push(line)
  }

  const height = lines.length * lineHeight
  let w = Math.max(104, width + 36), h = height + 24
  switch (node.shape) {
    case 'pill': w = Math.max(w, width + h); break
    case 'ellipse': w = Math.max(w, 1.42 * width + 24); h = 1.42 * height + 18; break
    case 'diamond': w = Math.max(128, 2 * width + 20); h = 2 * height + 32; break
    case 'underline': w = Math.max(96, width + 24); h = height + 14; break
  }
  return { w: Math.ceil(w), h: Math.ceil(h), lines, lineHeight }
}

const span = group => group.reduce((sum, item) => sum + item.span, 0)

export function layoutDiagram(model, force = false) {
  const mind = model.kind === 'mindmap', across = horizontal(model)
  const nodes = model.nodes.map(n => ({ ...n })), edges = model.edges.map(e => ({ ...e }))
  const graph = new Map(nodes.map(node => [node.id, { node, next: [], level: 0 }]))
  for (const edge of edges) {
    const a = graph.get(edge.from), b = graph.get(edge.to)
    if (!a || !b || a === b) continue
    a.next.push(b)
    b.incoming = true
  }

  // Ignore DFS back edges only for ranking. A map uses the first parent of each branch.
  const roots = [], order = [], finished = []
  function visit(item) {
    item.active = true
    order.push(item)
    item.next = item.next.filter(child => {
      if (child.active || (mind && child.done)) return false
      if (!child.done) visit(child)
      return true
    })
    item.active = false
    item.done = true
    if (mind) item.node.shape ??= item.incoming ? 'underline' : 'round'
    const { w, h } = nodeBox(item.node)
    item.size = across ? w : h
    item.span = mind ? Math.max(78, (across ? h : w) + 26, span(item.next)) : (across ? h : w) + 52
    finished.push(item)
  }
  // A component made entirely of cycles has no zero-indegree root.
  for (const root of [true, false]) {
    for (const item of graph.values()) {
      if (item.done || (root && item.incoming)) continue
      roots.push(item)
      visit(item)
    }
  }
  for (const item of finished.reverse()) {
    for (const child of item.next) child.level = Math.max(child.level, item.level + 1)
  }

  const levels = []
  for (const item of order) (levels[item.level] ??= []).push(item)
  const breadth = mind ? span(roots) : Math.max(0, ...levels.map(span))
  function spread(group, center) {
    let cursor = center - span(group) / 2
    for (const item of group) {
      item.cross = cursor + item.span / 2
      if (mind) spread(item.next, item.cross)
      cursor += item.span
    }
  }
  if (mind) spread(roots, breadth / 2)
  else for (const level of levels) spread(level, breadth / 2)

  let depth = 0, previous = 0
  for (const level of levels) {
    const half = Math.max(...level.map(item => item.size)) / 2
    depth += previous ? Math.max(mind && across ? 240 : 0, previous + half + (across ? 88 : 60)) : half
    for (const item of level) item.main = depth
    previous = half
  }
  for (const item of order) {
    const main = reversed(model) ? depth + previous - item.main : item.main
    // Center the default branch baseline (36px high) on the parent port.
    const cross = item.cross - (mind && across && item.node.shape === 'underline' ? 18 : 0)
    item.x = across ? main : cross
    item.y = across ? cross : main
  }
  for (const axis of ['x', 'y']) {
    const anchor = !force && order.find(item => Number.isFinite(item.node[axis]))
    const offset = anchor ? anchor.node[axis] - anchor[axis] : 0
    for (const item of order) {
      if (force || !Number.isFinite(item.node[axis])) item.node[axis] = item[axis] + offset
    }
  }
  return { ...model, nodes, edges }
}

function outline(node, { w, h }, dx, dy) {
  const a = w / 2, b = h / 2
  if (node.shape === 'underline') {
    const side = Math.sign(dx) || (dy < 0 ? -1 : 0)
    return [node.x + side * a, node.y + b]
  }
  const u = Math.abs(dx), v = Math.abs(dy)
  let t = 1 / Math.max(u / a, v / b)
  if (node.shape === 'ellipse') t = 1 / Math.hypot(u / a, v / b)
  if (node.shape === 'diamond') t = 1 / (u / a + v / b)
  const radius = node.shape === 'pill' ? Math.min(a, b) : node.shape === 'round' ? 10 : 1
  if (radius && u * t > a - radius && v * t > b - radius) {
    // Intersect the ray with the circle in the rounded corner.
    const x = a - radius, y = b - radius
    const d = u * u + v * v, p = u * x + v * y
    t = (p + Math.sqrt(Math.max(0, p * p - d * (x * x + y * y - radius * radius)))) / d
  }
  return [node.x + dx * t, node.y + dy * t]
}

const midpoint = (a, b) => [(a[0] + b[0]) / 2, (a[1] + b[1]) / 2]

function route(edge, model, a, b) {
  const dx = b.x - a.x, dy = b.y - a.y
  const boxA = nodeBox(a), boxB = nodeBox(b)
  if (!dx && !dy) {
    const [right, y] = outline(a, boxA, 1, 0)
    const end = outline(a, boxA, 0, a.shape === 'underline' ? 1 : -1)
    const top = end[1] + (a.shape === 'underline' ? 40 : -40)
    return { points: [[right, y], [right + 44, y], [right + 44, top], [a.x, top], end], label: [right + 44, top] }
  }
  const mind = model.kind === 'mindmap'
  const style = edge.style || (mind ? 'curve' : 'elbow')
  let across = horizontal(model)
  // A manually moved node may be beside its parent instead of below it.
  const gapX = Math.abs(dx) - (boxA.w + boxB.w) / 2
  const gapY = Math.abs(dy) - (boxA.h + boxB.h) / 2
  if (gapX <= 0 && gapY > 0) across = false
  if (gapY <= 0 && gapX > 0) across = true
  const delta = across ? dx : dy
  const backwards = delta * (reversed(model) ? -1 : 1) < 0
  const paired = (backwards || style === 'line') && model.edges.some(other => other.from === b.id && other.to === a.id)
  if (style === 'line') {
    const offset = paired ? 0.32 : 0
    const start = outline(a, boxA, dx - offset * dy, dy + offset * dx)
    const end = outline(b, boxB, -dx - offset * dy, -dy + offset * dx)
    return { points: [start, end], label: midpoint(start, end) }
  }

  // Route feedback links outside the main column. Also bypass an intervening step
  // on a straight shortcut so it doesn't look like two consecutive connections.
  const between = mind || (across ? dy : dx) ? [] : model.nodes.filter(n => across
    ? n.y === a.y && (n.x - a.x) * (n.x - b.x) < 0
    : n.x === a.x && (n.y - a.y) * (n.y - b.y) < 0)
  const bypass = (!mind && backwards && across === horizontal(model)) || paired || between.length
  if (bypass || !delta) across = !across
  const dir = bypass ? (backwards ? 1 : -1) : Math.sign(across ? dx : dy)
  const port = (node, box, sign) => outline(node, box, across ? sign : 0, across ? 0 : sign)
  const start = port(a, boxA, dir), end = port(b, boxB, bypass ? dir : -dir)
  const p = [...start], q = [...end]
  const axis = across ? 0 : 1
  const middle = midpoint(start, end)
  const curve = style === 'curve'
  let bend = middle[axis]
  if (bypass) {
    const sides = between.map(n => across ? dir * n.x + nodeBox(n).w / 2 : dir * n.y + nodeBox(n).h / 2)
    bend = dir * (Math.max(dir * start[axis], dir * end[axis], ...sides) + 60)
  }
  p[axis] = q[axis] = bend
  if (!curve && start[1 - axis] === end[1 - axis]) return { points: [start, end], label: middle }
  const label = midpoint(p, q)
  if (curve) label[axis] = (label[axis] * 3 + middle[axis]) / 4
  return { points: [start, p, q, end], label, curve }
}

export function edgePath(edge, model) {
  const a = model.nodes.find(n => n.id === edge.from), b = model.nodes.find(n => n.id === edge.to)
  if (!a || !b) return { d: '', x: 0, y: 0 }
  const { points, label: [x, y], curve } = route(edge, model, a, b)
  const [start, ...rest] = points
  const d = curve ? `M ${start} C ${rest.join(' ')}` : `M ${points.join(' L ')}`
  return { d, x, y }
}

export function diagramBounds(model) {
  if (!model.nodes.length) return { x: 0, y: 0, width: 1, height: 1 }
  let x = Infinity, y = Infinity, right = -Infinity, bottom = -Infinity
  function include(cx, cy, w = 0, h = 0) {
    x = Math.min(x, cx - w / 2)
    y = Math.min(y, cy - h / 2)
    right = Math.max(right, cx + w / 2)
    bottom = Math.max(bottom, cy + h / 2)
  }
  const nodes = new Map(model.nodes.map(node => [node.id, node]))
  for (const node of nodes.values()) {
    const { w, h } = nodeBox(node)
    include(node.x, node.y, w, h)
  }
  for (const edge of model.edges) {
    const a = nodes.get(edge.from), b = nodes.get(edge.to)
    if (!a || !b) continue
    const { points, label } = route(edge, model, a, b)
    for (const point of points) include(...point)
    if (edge.text) include(...label, textWidth(edge.text, 14) + 16, 24)
  }
  return { x, y, width: right - x, height: bottom - y }
}
