import katex from 'katex'

/** Accept existing Markdown and LaTeX delimiters once, keeping the inner TeX intact. */
export function unpackFormula(value) {
  const raw = String(value ?? '').trim()
  const display = /^\$\$([\s\S]*)\$\$$/.exec(raw) || /^\\\[([\s\S]*)\\\]$/.exec(raw)
  const inline = !display && (/^\$((?:\\.|[^$])*)\$$/s.exec(raw) || /^\\\(([\s\S]*)\\\)$/.exec(raw))
  return { tex: (display || inline)?.[1].trim() ?? raw, display: !!display || (!inline && raw.includes('\n')) }
}

export function formulaPreview(value, display) {
  const { tex } = unpackFormula(value)
  if (!tex) return { tex, html: '', error: '' }
  if (!display && /\r|\n/.test(tex)) return { tex, html: '', error: '行内公式需要写在一行。请改为独立公式，或去掉换行。' }
  try {
    const html = katex.renderToString(tex, {
      throwOnError: true, strict: false, displayMode: display, trust: false,
      output: 'htmlAndMathml', maxSize: 100, maxExpand: 1000,
    })
    return { tex, html, error: '' }
  } catch (error) {
    const position = Number.isInteger(error.position) ? '第 ' + (error.position + 1) + ' 个字符附近' : '公式中'
    const message = String(error.rawMessage || error.message || '').replace(/^KaTeX parse error:\s*/, '')
    let detail = message
    if (message.includes('Undefined control sequence')) detail = '无法识别命令 ' + message.split(':').at(-1).trim()
    else if (message.includes("Expected '}'") || message.includes("Expected 'EOF', got '}'")) detail = '花括号未配对，请检查 { 和 }。'
    else if (message.includes('Double superscript')) detail = '同一项有两个上标，请用花括号分组。'
    else if (message.includes('Double subscript')) detail = '同一项有两个下标，请用花括号分组。'
    return { tex, html: '', error: position + '有误，' + detail.slice(0, 200) }
  }
}
