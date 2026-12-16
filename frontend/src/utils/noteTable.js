export const MAX_ROWS = 200
export const MAX_COLS = 50
export const MAX_CELLS = 5000

function columnName(n) {
  return (n >= 26 ? 'A' : '') + String.fromCharCode(65 + n % 26)
}

export function validTableSize(rows, cols) {
  return Number.isInteger(rows) && rows >= 1 && rows <= MAX_ROWS
    && Number.isInteger(cols) && cols >= 1 && cols <= MAX_COLS && rows * cols <= MAX_CELLS
}

/** Row count includes the header. Both editors receive the same rectangular data. */
export function tableCells(value) {
  if (value != null && (typeof value !== 'object' || Array.isArray(value))) return null
  const { cells, rows = cells?.length ?? 2, cols = cells?.[0]?.length ?? 2 } = value || {}
  if (!validTableSize(rows, cols)) return null
  if (cells !== undefined) {
    if (!Array.isArray(cells) || cells.length !== rows) return null
    for (const row of cells) {
      if (!Array.isArray(row) || row.length !== cols) return null
      for (const cell of row) if (typeof cell !== 'string') return null
    }
    return cells.map(row => row.slice())
  }
  return Array.from({ length: rows }, (_, r) => Array.from({ length: cols }, (_, c) => r ? '' : '列' + columnName(c)))
}

// Excel copies tab-separated cells, with doubled quotes and quoted newlines.
// Reject partial rows rather than silently shifting content into other columns.
export function parseTableText(text, allowCsv = false) {
  if (!text || typeof text !== 'string') return null
  const delimiter = text.includes('\t') ? '\t' : allowCsv && text.includes(',') ? ',' : ''
  if (!delimiter) return null
  const input = text.replace(/\r\n?/g, '\n').replace(/\n$/, '')
  const cells = []
  let row = [], cell = '', quoted = false, closed = false
  for (let i = 0; i <= input.length; i++) {
    const ch = input[i]
    if (quoted) {
      if (ch === '"' && input[i + 1] === '"') { cell += '"'; i++ }
      else if (ch === '"') { quoted = false; closed = true }
      else if (ch === undefined) return null
      else cell += ch
    } else if (ch === delimiter || ch === '\n' || ch === undefined) {
      row.push(cell)
      if (row.length > MAX_COLS) return null
      cell = ''
      closed = false
      if (ch !== delimiter) {
        if (row.length < 2 || (cells.length && row.length !== cells[0].length)) return null
        if (!validTableSize(cells.length + 1, row.length)) return null
        cells.push(row)
        row = []
      }
    } else if (closed) return null
    else if (ch === '"' && !cell) quoted = true
    else cell += ch
  }
  return cells.length >= 2 && cells.some(r => r.some(v => v.trim())) ? cells : null
}

/** Use HTML only for a standalone, non-merged table. Never import clipboard markup. */
export function clipboardTable(text, html) {
  if (!html || !/<table[\s>]/i.test(html)) return parseTableText(text)
  const template = document.createElement('template')
  template.innerHTML = html
  const fragment = template.content
  const tables = fragment.querySelectorAll('table')
  if (tables.length !== 1) return null
  const table = tables[0]
  table.remove()
  fragment.querySelectorAll('style,script,title').forEach(el => el.remove())
  if (fragment.textContent.trim() || fragment.querySelector('img,video,svg,math')) return null
  if (table.querySelector('caption,img,svg,math,video') || table.rows.length < 2 || table.rows.length > MAX_ROWS) return null
  const cells = []
  for (const row of table.rows) {
    if (!validTableSize(cells.length + 1, row.cells.length)) return null
    const values = []
    for (const td of row.cells) {
      if (td.colSpan !== 1 || td.rowSpan !== 1) return null
      td.querySelectorAll('br').forEach(br => br.replaceWith('\n'))
      values.push(td.textContent)
    }
    cells.push(values)
  }
  return parseTableText(text) || tableCells({ cells })
}
