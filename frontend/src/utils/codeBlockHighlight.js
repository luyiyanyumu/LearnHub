import { classHighlighter, highlightTree } from '@lezer/highlight'
import { LanguageSupport, StreamLanguage } from '@codemirror/language'
import { terminalCodeLanguage } from './terminalCodeLanguages.js'

const CMD_KEYWORD = /^(?:assoc|call|cd|chdir|cls|color|copy|del|dir|echo|endlocal|erase|exit|for|ftype|goto|if|md|mkdir|move|path|pause|popd|pushd|rd|ren|rename|rmdir|set|setlocal|shift|start|type|ver|verify|vol)$/i

// CodeMirror's bundled stream modes cover Bash and PowerShell. Batch files use
// CMD quoting and percent expansions, which differ from both shells.
const cmd = {
  token(stream) {
    if (stream.sol() && stream.match(/^[ \t]*@?(?:rem(?:[ \t]|$)|::)/i)) {
      stream.skipToEnd()
      return 'comment'
    }
    if (stream.sol() && stream.match(/^[ \t]*:[^\s]+/)) return 'labelName'
    if (stream.eatSpace()) return null
    if (stream.match(/^"[^"]*(?:"|$)/)) return 'string'
    if (stream.match(/^(?:%~[a-z]*[0-9]|%%(?:~[a-z]*)?[a-z]|%[0-9*]|%[^%\r\n]+%|![^!\r\n]+!)/i)) return 'variableName'
    if (stream.match(/^\^[^\r\n]/)) return 'escape'
    if (stream.match(/^[a-z][\w.-]*/i)) return CMD_KEYWORD.test(stream.current()) ? 'keyword' : null
    if (stream.match(/^\d+/)) return 'number'
    if (stream.match(/^[@&|<>=()+]+/)) return 'operator'
    stream.next()
    return null
  },
  languageData: { commentTokens: { line: 'REM' } },
}

const streamSupport = parser => new LanguageSupport(StreamLanguage.define(parser))

const LANG_LOADERS = {
  python: () => import('@codemirror/lang-python').then(m => m.python()),
  java: () => import('@codemirror/lang-java').then(m => m.java()),
  javascript: () => import('@codemirror/lang-javascript').then(m => m.javascript()),
  typescript: () => import('@codemirror/lang-javascript').then(m => m.javascript({ typescript: true })),
  vue: () => import('@codemirror/lang-vue').then(m => m.vue()),
  html: () => import('@codemirror/lang-html').then(m => m.html()),
  css: () => import('@codemirror/lang-css').then(m => m.css()),
  json: () => import('@codemirror/lang-json').then(m => m.json()),
  yaml: () => import('@codemirror/lang-yaml').then(m => m.yaml()),
  xml: () => import('@codemirror/lang-xml').then(m => m.xml()),
  sql: () => import('@codemirror/lang-sql').then(m => m.sql()),
  go: () => import('@codemirror/lang-go').then(m => m.go()),
  rust: () => import('@codemirror/lang-rust').then(m => m.rust()),
  cpp: () => import('@codemirror/lang-cpp').then(m => m.cpp()),
  php: () => import('@codemirror/lang-php').then(m => m.php()),
  markdown: () => import('@codemirror/lang-markdown').then(m => m.markdown()),
  cmd: async () => streamSupport(cmd),
  bash: () => import('@codemirror/legacy-modes/mode/shell').then(m => streamSupport(m.shell)),
  powershell: () => import('@codemirror/legacy-modes/mode/powershell').then(m => streamSupport(m.powerShell)),
}
const languages = new Map()

/** Share language support between lightweight reading and the editor opened on demand. */
export async function loadCodeBlockLanguage(language) {
  const key = terminalCodeLanguage(language) || String(language || '').toLowerCase()
  if (!Object.hasOwn(LANG_LOADERS, key)) return null
  const loader = LANG_LOADERS[key]
  if (!languages.has(key)) languages.set(key, loader().catch(() => { languages.delete(key); return null }))
  return languages.get(key)
}

/** Text tokens only: Vue escapes their content, including HTML inside code. */
export function highlightCodeBlockLines(source, support) {
  const text = String(source ?? '')
  const ranges = []
  const parser = support?.language?.parser
  if (parser) highlightTree(parser.parse(text), classHighlighter, (from, to, className) => ranges.push({ from, to, className }))
  let rangeIndex = 0, offset = 0
  return text.split('\n').map(line => {
    const end = offset + line.length, tokens = []
    let position = offset
    while (rangeIndex < ranges.length && ranges[rangeIndex].to <= position) rangeIndex++
    while (position < end) {
      const range = ranges[rangeIndex]
      if (!range || range.from >= end) { tokens.push({ text: text.slice(position, end), className: '' }); break }
      if (range.from > position) tokens.push({ text: text.slice(position, range.from), className: '' })
      const from = Math.max(position, range.from), to = Math.min(end, range.to)
      tokens.push({ text: text.slice(from, to), className: range.className })
      position = to
      if (range.to <= end) rangeIndex++
    }
    offset = end + 1
    return tokens
  })
}
