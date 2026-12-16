import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { runInNewContext } from 'node:vm'
import { APPEARANCE_SKINS, initTheme, isDark, setSkin, setThemeMode, skin, themeMode } from './useTheme.js'

const bootstrap = readFileSync(new URL('../../index.html', import.meta.url), 'utf8').match(/<script>([\s\S]*?)<\/script>/)[1]

function browser(t, preferences) {
  const saved = new Map(Object.entries(preferences))
  const attrs = new Map(), classes = new Set()
  const media = { matches: false, addEventListener: (_, listener) => { media.change = listener } }
  const env = {
    localStorage: {
      getItem: key => saved.get(key) ?? null,
      setItem: (key, value) => saved.set(key, value),
      removeItem: key => saved.delete(key),
    },
    window: { matchMedia: () => media },
    document: { documentElement: {
      setAttribute: (key, value) => attrs.set(key, value),
      removeAttribute: key => attrs.delete(key),
      classList: {
        add: key => classes.add(key),
        remove: key => classes.delete(key),
        toggle: (key, enabled) => enabled ? classes.add(key) : classes.delete(key),
      },
    } },
    requestAnimationFrame: callback => callback(),
  }
  for (const [key, value] of Object.entries(env)) {
    const previous = Object.getOwnPropertyDescriptor(globalThis, key)
    Object.defineProperty(globalThis, key, { configurable: true, value })
    t.after(() => { if (previous) Object.defineProperty(globalThis, key, previous); else delete globalThis[key] })
  }
  return { saved, media, attrs, classes, firstPaint: () => runInNewContext(bootstrap, env) }
}

test('首帧和初始化使用同一套皮肤，未选择或未知的值回退到绿色', t => {
  assert.deepEqual(APPEARANCE_SKINS.map(option => option.name), ['经典', '绿色', '黑白极简', '流萤'])
  const { saved, attrs, classes, firstPaint } = browser(t, { 'learnhub-theme': 'dark' })
  for (const value of [null, ...APPEARANCE_SKINS.map(option => option.id), 'invalid']) {
    const expected = ['classic', 'mono', 'firefly'].includes(value) ? value : undefined
    saved.set('learnhub-skin', value)
    attrs.clear()
    classes.clear()
    firstPaint()
    assert.equal(attrs.get('data-skin'), expected)
    assert.ok(classes.has('dark'))
    initTheme()
    assert.equal(skin.value, expected ?? 'default')
    assert.equal(attrs.get('data-skin'), expected)
    assert.ok(isDark.value)
  }
})

test('切换皮肤不改变显示模式，恢复绿色清除皮肤偏好', t => {
  const { saved, media, attrs } = browser(t, {})
  initTheme()
  setSkin('mono')
  assert.equal(themeMode.value, 'auto')
  assert.equal(saved.get('learnhub-skin'), 'mono')
  media.change({ matches: true })
  assert.equal(isDark.value, true)
  assert.equal(attrs.get('data-skin'), 'mono')
  setThemeMode('light')
  setSkin('classic')
  setSkin('unknown')
  assert.equal(skin.value, 'classic')
  assert.equal(attrs.get('data-skin'), 'classic')
  assert.equal(saved.get('learnhub-skin'), 'classic')
  setSkin('default')
  assert.equal(attrs.has('data-skin'), false)
  assert.equal(saved.has('learnhub-skin'), false)
  assert.equal(saved.get('learnhub-theme'), 'light')
})
