import assert from 'node:assert/strict'
import test from 'node:test'
import { detectTerminalCodeLanguage } from './terminalCodeLanguages.js'

test('terminal language detection uses interpreter and shell-specific syntax', () => {
  const examples = [
    ['cmd', '@echo off\nset "SAMPLE=42"\necho %SAMPLE%'],
    ['cmd', '  call :sample\nexit /b 0'],
    ['cmd', String.raw`C:\Sandbox> dir`],
    ['bash', '\uFEFF#!/usr/bin/env -S bash -e\r\necho hello'],
    ['bash', 'set -euo pipefail'],
    ['bash', 'if [ -n "$SAMPLE" ]; then\n  echo "$SAMPLE"\nfi'],
    ['bash', '$ export SAMPLE=42'],
    ['powershell', 'param([string]$Name)\nWrite-Output $Name'],
    ['powershell', 'Get-ChildItem | Select-Object Name'],
    ['powershell', '$env:SAMPLE = "42"'],
    ['powershell', '#!/usr/bin/env pwsh\nWrite-Output "sample"'],
  ]
  for (const [language, code] of examples) assert.equal(detectTerminalCodeLanguage(code), language, code)
})

test('unlabelled shared commands, language mixtures and unrelated source stay unclassified', () => {
  for (const code of [
    '', 'echo hello', 'cd example\nls', 'echo "$HOME"', 'local value = 42',
    '[[ 1, 2 ]]', 'x = param([1, 2])', 'Get-Date(42)', 'echo "%s" value',
    '@echo off\nexport SAMPLE=42', 'Get-ChildItem\nset -euo pipefail',
    '#!/usr/bin/env python\nvalue = "Get-ChildItem"', 'def sample(x):\n    return x + 1',
  ]) assert.equal(detectTerminalCodeLanguage(code), '', code)
})
