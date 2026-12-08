export const TERMINAL_CODE_LANGUAGES = [
  { value: 'cmd', label: 'CMD' },
  { value: 'bash', label: 'Bash' },
  { value: 'powershell', label: 'PowerShell' },
]

const ALIASES = new Map([
  ['cmd', 'cmd'], ['bat', 'cmd'], ['batch', 'cmd'], ['dos', 'cmd'],
  ['bash', 'bash'], ['sh', 'bash'], ['zsh', 'bash'], ['shell', 'bash'],
  ['powershell', 'powershell'], ['pwsh', 'powershell'], ['ps1', 'powershell'], ['ps', 'powershell'],
])

export function terminalCodeLanguage(language) {
  return ALIASES.get(String(language ?? '').trim().toLowerCase()) || ''
}

const TERMINAL_SIGNALS = [
  ['cmd', [
    /^[a-z]:\\[^>]*>\s*\S/i,
    /^@echo[ \t]+(?:off|on)\b/i,
    /^@?(?:setlocal|endlocal)\b/i,
    /^@?(?:cd[ \t]+\/d\b|exit[ \t]+\/b\b|(?:goto|call)[ \t]+:)/i,
    /^@?(?:if[ \t]+(?:not[ \t]+)?errorlevel\b|for[ \t]+\/[fdlr]\b)/i,
    /^@?(?:echo|set|if|call|path|cd)[ \t]+.*%(?:~[a-z]*[0-9]|[a-z_][\w()]*%)/i,
  ]],
  ['bash', [
    /^(?:\$[ \t]+)?export[ \t]+[a-zA-Z_]\w*=/,
    /^(?:\$[ \t]+)?\[\[[ \t]+(?:["']?\$(?:\w|\{)|-[a-zA-Z][ \t])/,
    /^(?:\$[ \t]+)?set[ \t]+(?:-[a-z]+[ \t]+)?-[a-z]*o[ \t]+pipefail\b/,
    /^(?:if|elif)[ \t]+.+;[ \t]*then\b/,
    /^(?:for|while|until)[ \t]+.+;[ \t]*do\b/,
    /^case[ \t]+\$\{?\w+\}?[ \t]+in\b/,
  ]],
  ['powershell', [
    /^PS[ \t]+(?:[a-z]:\\|\/)[^>]*>\s*\S/i,
    /^#requires[ \t]+-(?:version|modules|runasadministrator)\b/i,
    /^(?:\[cmdletbinding\(\s*\)\]|param[ \t]*\([ \t]*(?:\[[\w.]+\][ \t]*)?\$\w+)/i,
    /^\$(?:env:\w+|PSVersionTable\b|\w+[ \t]*=[ \t]*(?:\[pscustomobject\])?@\{)/i,
    /^Get-(?:ChildItem|Content|Date|Item|Process|Command)(?:[ \t|;]|$)/i,
    /^(?:Select|Where|ForEach)-Object(?:[ \t|;]|$)/i,
    /^(?:Set-(?:Location|Content)|Write-(?:Host|Output)|New-Item|Invoke-RestMethod|Test-Path|Join-Path|Convert(?:To|From)-Json)(?:[ \t|;]|$)/i,
  ]],
]
const SHELL_SHEBANG = /^#![ \t]*(?:\S+\/)?(?:env[ \t]+(?:-S[ \t]+)?)?(bash|sh|pwsh|powershell)(?:[ \t]|$)/i

/** Infer only from distinctive shell syntax. Common commands and mixed snippets stay untyped. */
export function detectTerminalCodeLanguage(code) {
  const lines = String(code ?? '').trimStart().split(/\r\n?|\n/)
  if (lines[0].startsWith('#!')) return terminalCodeLanguage(lines[0].match(SHELL_SHEBANG)?.[1])

  let detected = ''
  for (const source of lines) {
    const line = source.trimStart()
    for (const [language, signals] of TERMINAL_SIGNALS) {
      if (!signals.some(pattern => pattern.test(line))) continue
      if (detected && detected !== language) return ''
      detected = language
    }
  }
  return detected
}
