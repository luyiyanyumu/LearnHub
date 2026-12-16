import { MERMAID_MAX_EDGES, mermaidSource } from './mermaidPreview.js'

// This is deliberately a subset. An unsupported statement must keep the *whole*
// diagram in the Mermaid editor, otherwise a visual edit could delete it.
const META = '%% learnhub-diagram-v1 '
const DIRECTIONS = ['LR', 'TD', 'RL', 'BT']
const SHAPES = {
  pill: ['([', '])'], ellipse: ['((', '))'], round: ['(', ')'], rect: ['[', ']'], diamond: ['{', '}'],
}
const ID = /^[A-Za-z0-9_\u3400-\u9fff]+(?:-[A-Za-z0-9_\u3400-\u9fff]+)*/
const RESERVED = /^(?:graph|flowchart|mindmap|direction|subgraph|end|style|linkStyle|classDef|class|click|default|interpolate|accTitle|accDescr|href|call|_self|_blank|_parent|_top|__proto__|prototype|constructor)\b/
const isId = id => typeof id === 'string' && id.length <= 100 && ID.exec(id)?.[0] === id && !RESERVED.test(id)
const isColor = value => typeof value === 'string' && /^#[a-f0-9]{6}$/i.test(value)
const isBoolean = value => typeof value === 'boolean'
const isCoord = value => Number.isFinite(value) && Math.abs(value) <= 1000000
const isText = value => typeof value === 'string' && value.length <= 2000 && !/[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/.test(value)
const NODE_STYLE = {
  x: isCoord, y: isCoord, color: isColor, stroke: isColor, fill: isColor, bold: isBoolean,
  fontSize: value => Number.isFinite(value) && value >= 8 && value <= 96,
}
const EDGE_STYLE = {
  color: isColor, style: value => ['curve', 'line', 'elbow'].includes(value),
  width: value => Number.isFinite(value) && value >= 0.5 && value <= 16,
}
const BRANCH_STYLE = { ...EDGE_STYLE, id: isId, arrow: isBoolean, dashed: isBoolean, text: isText }
// Short keys keep the comment within the Mermaid source limit. In particular a
// literal "style" token followed by JSON escapes looks like a CSS directive.
const FIELDS = { color: 'c', fill: 'f', stroke: 's', fontSize: 'z', bold: 'b', style: 'l', width: 'w', dashed: 'd', arrow: 'a', text: 't' }

function check(ok, message = '该图包含暂不支持的格式，请在 Mermaid 源码中编辑。') {
  if (!ok) throw new Error(message)
}

function pick(item, rules, reading = false) {
  check(item && typeof item === 'object' && !Array.isArray(item))
  const unknown = reading ? new Set(Object.keys(item)) : null
  const result = {}
  for (const [key, validate] of Object.entries(rules)) {
    const field = FIELDS[key] || key
    unknown?.delete(field)
    const value = item[reading ? field : key]
    if (value === undefined) continue
    check(validate(value), '节点或连线的格式值无效，请检查字号、颜色、位置和线宽。')
    result[reading ? key : field] = value
  }
  check(!unknown?.size)
  return result
}

// Mermaid numeric entities keep quotes, line breaks and directives inside a
// literal label. Encode '#' in the same pass so input like "#34;" stays literal.
function encode(text) {
  check(isText(text), '单个节点或连线文字不能超过 2000 字符或包含控制字符。')
  return text.replace(/["#%\x60\\<>@\r\n\u2028\u2029]|d(?=irection\s+(?:TD|TB|BT|LR|RL))/g, c => '#' + c.charCodeAt(0) + ';')
}

function decode(raw) {
  check(!/["\x60]|%%|<[^<>]+>/.test(raw))
  const text = raw.replace(/#(\w+);/g, (_, digits) => {
    check(/^\d+$/.test(digits))
    return String.fromCodePoint(Number(digits))
  })
  check(isText(text) && text.trim())
  return text
}

function label(input, close) {
  const quoted = input.startsWith('"')
  const end = quoted ? input.indexOf('"', 1) : input.indexOf(close)
  check(end > 0)
  const start = end + Number(quoted)
  check(input.startsWith(close, start))
  const raw = quoted ? input.slice(1, end) : input.slice(0, end).trim()
  if (!quoted) check(!/[[\](){}|]|^[/\\]|[/\\]$/.test(raw))
  return [decode(raw), input.slice(start + close.length).trimStart()]
}

function readNode(input, mind) {
  const id = ID.exec(input)?.[0] || ''
  const tail = input.slice(id.length).trimStart()
  for (const [shape, [open, close]] of Object.entries(SHAPES)) {
    if (!tail.startsWith(open)) continue
    check(!mind || !['diamond', 'pill'].includes(shape))
    const [text, rest] = label(tail.slice(open.length), close)
    return [{ id, text, shape }, rest]
  }
  if (!mind) return [{ id, text: id }, tail]
  check(!/[[\](){}]|::|@\{|^mindmap\b/i.test(input))
  return [{ id: '', text: decode(input) }, '']
}

// Permit "graph TD; A --> B" and one statement per line. Do not split
// semicolons inside our quoted labels, including escaped Mermaid entities.
function statements(source) {
  let quoted = false, start = 0
  const parts = []
  for (let i = 0; i <= source.length; i++) {
    if (source[i] === '"') quoted = !quoted
    if (i === source.length || source[i] === '\n' || (!quoted && source[i] === ';')) {
      check(!quoted)
      const part = source.slice(start, i).trim()
      if (part) parts.push(part)
      start = i + 1
    }
  }
  return parts
}

function readFlow(source) {
  const [header, ...lines] = statements(source)
  const direction = /^(?:flowchart|graph)\s+(LR|TD|TB|RL|BT)$/.exec(header)?.[1]
  check(direction)
  const nodes = new Map(), edges = []
  function node(input) {
    const [next, rest] = readNode(input, false)
    check(isId(next.id))
    const prev = nodes.get(next.id)
    if (prev?.shape && next.shape) check(prev.shape === next.shape && prev.text === next.text)
    if (!prev || next.shape) nodes.set(next.id, next)
    return [next.id, rest]
  }
  for (const line of lines) {
    let [from, rest] = node(line)
    while (rest) {
      const id = ID.exec(rest)?.[0]
      const explicit = id && rest[id.length] === '@'
      if (explicit) rest = rest.slice(id.length + 1)
      const match = /^(-->|---(?![ox])|-\.-(?:>|(?![ox])))/.exec(rest) || /^--(?![->xo])(.+?)(-->|---)/.exec(rest)
      check(match)
      const arrow = match.at(-1)
      rest = rest.slice(match[0].length).trimStart()
      const edge = { from, arrow: arrow.endsWith('>'), dashed: arrow.includes('.') }
      if (explicit) edge.id = id
      if (match.length === 3) {
        check(!/--|\|/.test(match[1]))
        edge.text = decode(match[1].trim())
      } else if (rest.startsWith('|')) [edge.text, rest] = label(rest.slice(1), '|')
      const [to, tail] = node(rest)
      edges.push({ ...edge, to })
      from = to
      rest = tail
    }
  }
  return { kind: 'flowchart', direction: direction === 'TB' ? 'TD' : direction, nodes: [...nodes.values()], edges }
}

function readMind(lines) {
  check(lines[0].trim() === 'mindmap')
  const stack = [], nodes = [], edges = []
  for (const line of lines.slice(1)) {
    const indent = line.length - line.trimStart().length
    const [node, rest] = readNode(line.trim(), true)
    check(!rest)
    if (stack.length) {
      const child = stack.at(-1).indent < indent
      while (stack.at(-1)?.indent > indent) stack.pop()
      if (!child) {
        check(stack.at(-1)?.indent === indent)
        stack.pop()
      }
      check(stack.length)
      edges.push({ parent: stack.at(-1).node, child: node })
    }
    nodes.push(node)
    stack.push({ indent, node })
  }
  assignIds(nodes, 'n')
  return { kind: 'mindmap', direction: 'LR', nodes,
    edges: edges.map(({ parent, child }) => ({ from: parent.id, to: child.id, arrow: false })) }
}

function assignIds(items, prefix, used = new Set()) {
  for (const { id } of items) {
    if (!id) continue
    check(isId(id) && !used.has(id))
    used.add(id)
  }
  let i = 1
  for (const item of items) {
    if (item.id) continue
    while (used.has(prefix + i)) i++
    item.id = prefix + i++
  }
}

function restore(model, meta) {
  const mind = model.kind === 'mindmap'
  check(meta && typeof meta === 'object' && !Array.isArray(meta))
  check(Object.keys(meta).every(key => ['n', 'e', 'd'].includes(key)))
  if (meta.d !== undefined) {
    check(mind && DIRECTIONS.includes(meta.d))
    model.direction = meta.d
  }
  for (const [group, items, rules] of [
    ['n', model.nodes, { ...NODE_STYLE, shape: value => [null, 'underline', 'diamond', 'pill'].includes(value) }],
    ['e', model.edges, mind ? BRANCH_STYLE : EDGE_STYLE],
  ]) {
    const styles = meta[group]
    if (styles === undefined) continue
    check(styles && typeof styles === 'object' && !Array.isArray(styles))
    const byId = new Map(items.map(item => [group === 'e' && mind ? item.to : item.id, item]))
    for (const [id, values] of Object.entries(styles)) {
      check(isId(id))
      const attrs = pick(values, rules, true)
      const item = byId.get(id)
      if (!item) continue // deleted in the source editor
      // Explicit Mermaid shape edits take priority over a previous fallback.
      if (group === 'n' && item.shape !== 'rect') delete attrs.shape
      Object.assign(item, attrs)
      if (item.shape === null) delete item.shape
    }
  }
}

function validate({ kind, direction, nodes, edges }) {
  check(['flowchart', 'mindmap'].includes(kind) && DIRECTIONS.includes(direction))
  check(Array.isArray(nodes) && nodes.length && nodes.length <= MERMAID_MAX_EDGES + 1, '请保留 1 到 301 个节点。')
  check(Array.isArray(edges) && edges.length <= MERMAID_MAX_EDGES, '连线不能超过 300 条。')
  const ids = new Set()
  for (const node of nodes) {
    check(isId(node.id) && !ids.has(node.id))
    check(isText(node.text) && node.text.trim(), '节点文字不能为空，且不能超过 2000 字符。')
    ids.add(node.id)
  }
  const connections = new Set()
  for (const edge of edges) {
    check(ids.has(edge.from) && ids.has(edge.to) && edge.from !== edge.to)
    check(edge.text === undefined || isText(edge.text), '连线文字不能超过 2000 字符。')
    check(edge.arrow === undefined || isBoolean(edge.arrow))
    check(edge.dashed === undefined || isBoolean(edge.dashed))
    const key = edge.from + ':' + edge.to
    check(!connections.has(key))
    connections.add(key)
  }
  for (const edge of edges) {
    check(isId(edge.id) && !ids.has(edge.id))
    ids.add(edge.id)
  }
}

export function noteDiagramKind(source) {
  const header = typeof source === 'string' ? source.trimStart() : ''
  if (/^mindmap\b/.test(header)) return 'mindmap'
  if (/^(flowchart|graph)\b/.test(header)) return 'flowchart'
  return 'other'
}

export function parseNoteDiagram(source) {
  try {
    const lines = mermaidSource(source).trim().split(/\r?\n/).filter(line => line.trim())
    const last = lines.at(-1).trim()
    const meta = last.startsWith(META) ? JSON.parse(lines.pop().trim().slice(META.length)) : {}
    check(!lines.some(line => line.includes('%%')))
    const model = noteDiagramKind(source) === 'mindmap' ? readMind(lines) : readFlow(lines.join('\n'))
    restore(model, meta)
    assignIds(model.edges, 'e', new Set(model.nodes.map(node => node.id)))
    validate(model)
    return model
  } catch {
    return null
  }
}

export function serializeNoteDiagram(model) {
  validate(model)
  const { nodes, edges, direction } = model
  const mind = model.kind === 'mindmap'
  const lines = [mind ? 'mindmap' : 'flowchart ' + direction]
  const meta = { n: {}, e: {} }
  function writeNode(node, depth) {
    const attrs = pick(node, NODE_STYLE)
    let shape = node.shape
    check(shape === undefined || shape === 'underline' || (typeof shape === 'string' && Object.hasOwn(SHAPES, shape)))
    if (!shape || shape === 'underline' || (mind && ['diamond', 'pill'].includes(shape))) {
      attrs.shape = shape ?? null
      shape = 'rect'
    }
    if (Object.keys(attrs).length) meta.n[node.id] = attrs
    const [open, close] = SHAPES[shape]
    lines.push('  '.repeat(depth) + node.id + open + '"' + encode(node.text) + '"' + close)
  }
  if (mind) {
    meta.d = direction
    const byId = new Map(nodes.map(node => [node.id, node]))
    const branches = new Map(nodes.map(node => [node.id, []]))
    for (const edge of edges) branches.get(edge.from).push(edge)
    function visit(id, depth) {
      writeNode(byId.get(id), depth)
      for (const edge of branches.get(id)) {
        check(!Object.hasOwn(meta.e, edge.to) && edge.to !== nodes[0].id, '思维导图的分支只能有一个上级。')
        meta.e[edge.to] = pick(edge, BRANCH_STYLE)
        visit(edge.to, depth + 1)
      }
    }
    visit(nodes[0].id, 1)
    check(lines.length === nodes.length + 1, '请将所有分支连接到中心节点。')
  } else {
    for (const node of nodes) writeNode(node, 1)
    for (const edge of edges) {
      const attrs = pick(edge, EDGE_STYLE)
      if (Object.keys(attrs).length) meta.e[edge.id] = attrs
      const arrow = edge.dashed ? '-.-' + (edge.arrow === false ? '' : '>') : edge.arrow === false ? '---' : '-->'
      const text = edge.text?.trim() ? '|"' + encode(edge.text) + '"|' : ''
      lines.push('  ' + edge.from + ' ' + edge.id + '@' + arrow + text + ' ' + edge.to)
    }
  }
  if (!Object.keys(meta.n).length) delete meta.n
  if (!Object.keys(meta.e).length) delete meta.e
  if (Object.keys(meta).length) {
    const json = JSON.stringify(meta).replace(/[%\x60<>@\u2028\u2029]/g, c => '\\u' + c.charCodeAt(0).toString(16).padStart(4, '0'))
    lines.push(META + json)
  }
  return mermaidSource(lines.join('\n'))
}
