import { parser, Strikethrough } from '@lezer/markdown'

// Interpret only the selected lines. Let the Markdown parser find paired
// emphasis, nested links, escapes and code; never replace markup by regex
// across literal code, URLs or TeX.
const md = parser.configure([Strikethrough, {
  defineNodes: ['Literal'],
  parseInline: [{
    name: 'Literal', before: 'Escape',
    parse(cx, ch, pos) {
      if (ch !== 36 && ch !== 92 && ch !== 60) return -1
      const token = /(?:\$\$(?:\\.|[^$\\])+\$\$|\$(?!\s)(?:\\.|[^$\\])+(?<!\s)\$(?!\d)|\\\(.+?\\\)|\\\[.+?\\\]|<code\b[^>]*>.*?<\/code>)/iy
      token.lastIndex = pos
      const literal = token.exec(cx.text)
      return literal ? cx.addElement(cx.elt('Literal', pos, pos + literal[0].length)) : -1
    },
  }],
}])
const tagStyle = {
  b: 'bold', strong: 'bold', i: 'italic', em: 'italic', s: 'strike', strike: 'strike',
  del: 'strike', u: 'underline', ins: 'underline', sup: 'sup', sub: 'sub', mark: 'bg',
}
const syntax = { StrongEmphasis: 'bold', Emphasis: 'italic', Strikethrough: 'strike', Link: 'link', InlineCode: 'inlineCode' }
const css = { color: 'color', bg: 'background-color', size: 'font-size' }
const wrappers = { bold: '**', italic: '*', strike: '~~', underline: 'u', sup: 'sup', sub: 'sub' }
const defaults = { bold: false, italic: false, underline: false, strike: false, sup: false, sub: false, color: '', bg: '', size: null }

function attributes(open) {
  const style = /\sstyle\s*=\s*(["'])(.*?)\1/i.exec(open)?.[2] ?? ''
  const result = {}
  for (const decl of style.split(';')) {
    const [prop, value] = decl.toLowerCase().split(':').map(v => v.trim())
    if (!value) continue
    if (prop === 'color') result.color = value
    if (prop === 'background-color') result.bg = value
    if (prop === 'font-size' && /^\d+(\.\d+)?px$/i.test(value)) result.size = parseFloat(value)
  }
  return result
}

export function styleOf(run) {
  const style = { ...defaults, inlineCode: false }
  for (const mark of run?.marks || []) {
    if (mark.kind === 'font') Object.assign(style, mark.attrs)
    else if (mark.kind === 'bg') style.bg = '#fff3a3'
    else if (mark.kind in style) style[mark.kind] = true
  }
  return style
}

// Token ranges are source offsets, including the delimiters. A partial
// selection splits text leaves only, never individual HTML tags or link URLs.
export function inlineRuns(body, from, to, onLink) {
  const runs = [], marks = [], tags = []
  let offset = 0
  function run(end, literal = false) {
    const boundaries = literal ? [end] : [Math.min(end, from), Math.min(end, to), end]
    for (const stop of boundaries) {
      if (offset >= stop) continue
      const selected = from === to ? offset <= from && from <= stop : offset < to && stop > from
      const caret = from === to && selected ? from - offset : null
      runs.push({ text: body.slice(offset, stop), from: offset, to: stop, selected, caret, literal, marks: marks.slice() })
      offset = stop
    }
  }
  function consume(nodes) {
    for (const node of nodes) {
      const name = md.nodeSet.types[node.type].name
      const kind = syntax[name]
      if (kind) {
        const children = node.children
        const start = children[0].to
        const last = kind === 'link' ? children.find((c, index) => index && md.nodeSet.types[c.type].name === 'LinkMark') : children.at(-1)
        if (!last) continue
        run(node.from)
        offset = start
        const mark = { kind, start: node.from, open: body.slice(node.from, start), end: last.from, close: body.slice(last.from, node.to) }
        if (kind === 'link' && onLink && mark.close.startsWith('](')) {
          const destination = children.find(c => md.nodeSet.types[c.type].name === 'URL')
          const urlFrom = destination?.from ?? last.to + 1
          onLink({ from: node.from, to: node.to, start, end: last.from, urlFrom, urlTo: destination?.to ?? urlFrom, mark })
        }
        marks.push(mark)
        consume(children.slice(1, children.indexOf(last)))
        run(last.from, kind === 'inlineCode')
        marks.splice(marks.indexOf(mark), 1)
        offset = node.to
      } else if (name === 'HTMLTag') {
        const raw = body.slice(node.from, node.to)
        const match = /^<(\/?)(font|span|mark|u|s|strike|del|ins|sup|sub|strong|em|b|i)\b/i.exec(raw)
        const tag = match?.[2].toLowerCase()
        if (match && !match[1] && !raw.endsWith('/>')) {
          run(node.from)
          const mark = { kind: tagStyle[tag] || 'font', start: node.from, open: raw, tag, attrs: attributes(raw) }
          tags.push(mark)
          marks.push(mark)
          offset = node.to
        } else if (tag && tags.at(-1)?.tag === tag) {
          run(node.from)
          const mark = tags.pop()
          mark.end = node.from
          mark.close = raw
          marks.splice(marks.indexOf(mark), 1)
          offset = node.to
        } else {
          run(node.from)
          run(node.to, true)
        }
      } else if (['Literal', 'Image', 'Autolink', 'Escape', 'Entity'].includes(name)) {
        run(node.from)
        run(node.to, true)
      }
    }
  }
  consume(md.parseInline(body, 0))
  run(body.length)
  // Never round-trip broken HTML or empty wrappers, which have no text run.
  if (tags.length || serialize(runs).text !== body) return null
  return runs
}

export function appearancePatch(name, value, state) {
  if (name === 'clear') return defaults
  if (name === 'paint') {
    const patch = {}
    for (const [key, val] of Object.entries(value || {})) {
      if (!Object.hasOwn(defaults, key) || val === 'mixed' || val === undefined) continue
      if (Object.hasOwn(css, key)) {
        const item = appearancePatch(key, val, state)
        if (!item) return null
        Object.assign(patch, item)
      } else if (typeof val === 'boolean') patch[key] = val
    }
    return Object.keys(patch).length ? patch : null
  }
  if (Object.hasOwn(css, name)) {
    if (name === 'size' && value != null && !(Number(value) > 0 && Number(value) <= 256)) return null
    if (name !== 'size' && value && !/^(?:#[a-f\d]{3,8}|rgba?\([\d.,%\s]+\)|[a-z]+)$/i.test(value)) return null
    return { [name]: value == null ? defaults[name] : name === 'size' ? Number(value) : String(value) }
  }
  if (Object.hasOwn(wrappers, name)) {
    const patch = { [name]: state[name] !== true }
    if (patch.sup) patch.sub = false
    if (patch.sub) patch.sup = false
    return patch
  }
  return null
}

function applyAppearance(marks, patch) {
  const result = []
  const declarations = Object.entries(css).filter(([key]) => patch[key])
    .map(([key, prop]) => prop + ': ' + patch[key] + (key === 'size' ? 'px' : ''))
  const changed = Object.entries(css).filter(([key]) => Object.hasOwn(patch, key)).map(([, prop]) => prop)
  for (const mark of marks) {
    if (Object.hasOwn(patch, mark.kind)) continue
    if (mark.kind !== 'font' || !changed.length) {
      result.push(mark)
      continue
    }
    // Keep unrelated styles and HTML attributes (especially anchors and IDs).
    const open = mark.open.replace(/\sstyle\s*=\s*(["'])(.*?)\1/i, (_, quote, original) => {
      const kept = original.split(';').map(x => x.trim())
        .filter(x => x && !changed.includes(x.split(':')[0].trim().toLowerCase()))
      kept.push(...declarations.splice(0))
      return kept.length ? ' style=' + quote + kept.join('; ') + quote : ''
    })
    if (!/^<(font|span)\s*>$/i.test(open)) result.push({ ...mark, open })
  }
  for (const [key, delimiter] of Object.entries(wrappers)) {
    if (!patch[key]) continue
    const tag = /^[a-z]/.test(delimiter)
    result.push({ kind: key, open: tag ? '<' + delimiter + '>' : delimiter, close: tag ? '</' + delimiter + '>' : delimiter })
  }
  if (declarations.length) result.push({ kind: 'font', open: '<font style="' + declarations.join('; ') + '">', close: '</font>' })
  return result
}

function serialize(runs, merge = false) {
  let text = '', from, to, open = [], previousSelected = false
  for (const run of runs) {
    let shared = 0
    const next = run?.marks ?? []
    while (shared < Math.min(next.length, open.length)) {
      const a = open[shared], b = next[shared]
      const adjacent = merge && (previousSelected || run.selected) && a.kind !== 'link' && a.kind !== 'inlineCode'
      if (a !== b && !(adjacent && a.open === b.open && a.close === b.close)) break
      shared++
    }
    for (let i = open.length - 1; i >= shared; i--) text += open[i].close
    for (let i = shared; i < next.length; i++) text += next[i].open
    open = next
    previousSelected = run.selected
    if (run.selected) from ??= text.length + (run.caret ?? 0)
    if (run.selected) to = text.length + (run.caret ?? run.text.length)
    text += run.text
  }
  for (let i = open.length - 1; i >= 0; i--) text += open[i].close
  return { text, from, to }
}

const fallbackTags = { bold: 'strong', italic: 'em', strike: 's' }

export function rewriteRuns(runs, patch, html = false) {
  const changed = runs.map(run => {
    if (!run.selected) return { ...run }
    if (patch.inlineCode === false) return { ...run, marks: run.marks.filter(m => m.kind !== 'inlineCode') }
    if (run.literal && patch !== defaults) return run
    return { ...run, marks: applyAppearance(run.marks, patch) }
  })
  // Splitting an outer style partway through a label must not split one
  // link into three repeated destinations. Place that link around the styles.
  const links = new Set(changed.filter(r => r.selected).flatMap(r => r.marks.filter(m => m.kind === 'link')))
  const partial = new Set(changed.filter(r => !r.selected).flatMap(r => r.marks.filter(m => links.has(m))))
  if (partial.size) {
    for (const run of changed) {
      const index = run.marks.findIndex(m => partial.has(m))
      if (index > 0) run.marks = [run.marks[index], ...run.marks.slice(0, index), ...run.marks.slice(index + 1)]
    }
  }
  const result = serialize(changed, true)
  if (result.from == null) return result
  // CommonMark flanking rules reject e.g. 甲**<u>字</u>**乙. Only fall
  // back to HTML for affected styles if delimiters would leak into the text.
  if (!html) {
    const parsed = inlineRuns(result.text, result.from, result.to)
    const content = items => items.map(item => item.text).join('')
    if (parsed && content(parsed) === content(changed)) return result
  }
  const affected = new Set([...runs, ...changed].filter(r => r.selected).flatMap(r => r.marks))
  return serialize(changed.map(run => ({
    ...run,
    marks: run.marks.map(mark => {
      const tag = fallbackTags[mark.kind]
      if (!tag || mark.tag || (!html && !affected.has(mark))) return mark
      return { kind: mark.kind, open: '<' + tag + '>', close: '</' + tag + '>' }
    }),
  })), true)
}
