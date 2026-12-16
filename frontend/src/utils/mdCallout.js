import { calloutAttrs } from './callout.js'

// Optional plain title on the opener, e.g. ":::warning 提交前检查".
// A bare ::: retains the existing untyped syntax.
const OPEN_RE = /^:::(?:([A-Za-z][\w-]*)(?:[ \t]+(.+))?)?$/
const CLOSE_RE = /^:::\s*$/

export default function mdCallout(md) {
  md.block.ruler.before('fence', 'md_callout', calloutRule, {
    alt: ['paragraph', 'reference', 'blockquote', 'list'],
  })

  function calloutRule(state, startLine, endLine, silent) {
    const pos = state.bMarks[startLine] + state.tShift[startLine]
    const max = state.eMarks[startLine]
    if (state.src.charCodeAt(pos) !== 0x3a /* : */) return false
    const m = state.src.slice(pos, max).trim().match(OPEN_RE)
    if (!m) return false
    if (silent) return true

    // 找配对的收尾 :::（找不到 = 不是完整容器，放回普通段落渲染）
    let close = -1
    for (let i = startLine + 1; i < endLine; i++) {
      const p = state.bMarks[i] + state.tShift[i]
      if (CLOSE_RE.test(state.src.slice(p, state.eMarks[i]).trim())) {
        close = i
        break
      }
    }
    if (close < 0) return false

    const openTk = new state.Token('html_block', '', 0)
    const attrs = calloutAttrs(m[1] || 'default', m[2])
    const html = Object.entries(attrs).map(([key, value]) => key + '="' + md.utils.escapeHtml(value) + '"').join(' ')
    openTk.content = '<div ' + html + '>\n'
    openTk.map = [startLine, close + 1]
    state.tokens.push(openTk)

    // 容器内部仍按 markdown 正常解析（标题/列表/代码块都可用）
    const oldParent = state.parentType
    const oldLineMax = state.lineMax
    state.parentType = 'blockquote'
    state.lineMax = close
    state.md.block.tokenize(state, startLine + 1, close)
    state.parentType = oldParent
    state.lineMax = oldLineMax

    const closeTk = new state.Token('html_block', '', 0)
    closeTk.content = '</div>\n'
    state.tokens.push(closeTk)
    state.line = close + 1
    return true
  }
}
