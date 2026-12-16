import { BookOpen, Bot, CopyMinus, Languages, ListPlus, PanelsTopLeft, PenLine, Sparkles, Volume2 } from '@lucide/vue'
import { tools } from './noteToolbar.js'

export const selectionTools = {
  ...tools,
  ai: { label: 'AI 助手', icon: Sparkles },
  explain: { label: '解释选文', icon: BookOpen },
  polish: { label: '润色', icon: PenLine },
  expand: { label: '扩写', icon: ListPlus },
  shorten: { label: '精简', icon: CopyMinus },
  translate: { label: '翻译', icon: Languages },
  speak: { label: '发音', icon: Volume2 },
  quickRef: { label: '生成速查卡', icon: PanelsTopLeft },
  agent: { label: '发送给智能体', icon: Bot },
  codeBlock: { ...tools.codeBlock, label: '转为代码块' },
  formula: { ...tools.formula, label: '转为公式' },
}

export const selectionActions = ['explain', 'polish', 'expand', 'shorten', 'translate', 'speak', 'quickRef']

// Keep the AI entry visible. Hidden formatting commands remain available via More.
export function selectionLayout(width) {
  const divider = 7
  const units = { para: 76, bold: 32, italic: 32, underline: 32, color: 33, bg: 33, link: 32, ai: 70, more: 32 }
  const groups = [['para'], ['bold', 'italic', 'underline'], ['color', 'bg', 'link'], ['ai']]
  const hidden = new Set()
  let row, barWidth
  for (const key of ['para', 'link', 'color', 'underline', 'italic', 'bg', 'bold', null]) {
    row = groups.map(g => g.filter(k => !hidden.has(k))).filter(g => g.length)
    if (hidden.size) row.at(-1).push('more')
    barWidth = row.flat().reduce((n, k) => n + units[k], 10 + divider * (row.length - 1))
    if (barWidth <= width - 16 || !key) break
    hidden.add(key)
  }
  return {
    row, units, divider, barWidth, compact: true,
    more: groups.flat().filter(k => hidden.has(k)),
    ai: [...selectionActions, 'agent', 'codeBlock', 'formula'],
  }
}

// Prefer the first line above the selection, then the last line below. For a very
// long selection stay near its active edge instead of covering the reading area.
export function selectionPosition(first, last, viewport, bounds, width, height, backward) {
  const top = Math.max(bounds.top, viewport.top + 8)
  const bottom = Math.min(bounds.bottom, viewport.bottom - 8)
  if (last.bottom <= top || first.top >= bottom || bottom - top < height) return null
  const above = first.top - height - 8
  const below = last.bottom + 8
  const fitAbove = above >= top
  const fitBelow = below + height <= bottom
  const anchor = fitAbove || (!fitBelow && backward) ? first : last
  const y = fitAbove ? above : fitBelow ? below : backward ? bottom - height : top
  const center = (anchor.left + anchor.right - width) / 2
  return {
    left: Math.round(Math.max(viewport.left + 8, Math.min(center, viewport.right - width - 8))),
    top: Math.round(y),
    above: y < anchor.top,
  }
}

// If the menu needs to flip across the toolbar, also skip the selected text.
// A short viewport uses a scrolling menu instead of obscuring the active line.
export function selectionMenu(point, first, last, viewport, height) {
  const upper = Math.min(point.top, first.top)
  const lower = Math.max(point.top + height, last.bottom)
  const above = upper - viewport.top - 28
  const below = viewport.bottom - lower - 28
  if (Math.max(above, below) < 100) {
    return { placement: point.above ? 'top-start' : 'bottom-start', offset: 7 }
  }
  const up = point.above ? above >= 370 || above >= below : below < 370 && above > below
  return {
    placement: up ? 'top-start' : 'bottom-start',
    offset: Math.ceil(7 + (up ? point.top - upper : lower - point.top - height)),
    maxHeight: Math.floor(up ? above : below),
  }
}

export function agentSelectionMessage(title, text) {
  return '来自笔记《' + (title?.trim() || '无标题笔记') + '》的选文\n\n' + text.replace(/\r\n?/g, '\n').replace(/^/gm, '> ')
}
