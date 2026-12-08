import hljs from 'highlight.js/lib/core'
import bash from 'highlight.js/lib/languages/bash'
import dos from 'highlight.js/lib/languages/dos'
import powershell from 'highlight.js/lib/languages/powershell'
import shell from 'highlight.js/lib/languages/shell'
import { detectTerminalCodeLanguage, terminalCodeLanguage } from './terminalCodeLanguages.js'

const highlighter = hljs.newInstance()
highlighter.registerLanguage('bash', bash)
highlighter.registerLanguage('cmd', dos)
highlighter.registerLanguage('powershell', powershell)
highlighter.registerLanguage('shell', shell)

export function highlightTerminalCode(code, tag) {
  const label = String(tag ?? '').trim().toLowerCase()
  const language = label === 'shell' ? 'shell'
    : !label || label === 'auto' ? detectTerminalCodeLanguage(code) : terminalCodeLanguage(label)
  if (!language) return null
  try {
    return { language, html: highlighter.highlight(code, { language, ignoreIllegals: true }).value }
  } catch {
    return null
  }
}
