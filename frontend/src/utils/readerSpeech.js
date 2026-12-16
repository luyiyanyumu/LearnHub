import { createReaderVoices } from './readerVoices.js'

const languages = new Map([
  ['简体中文', 'zh-CN'], ['English', 'en-US'], ['日本語', 'ja-JP'], ['한국어', 'ko-KR'],
])

// Translations have a known target. For selections and editable source text
// use script cues locally, without making a translation/language detection call.
export function speechLocale(text, target, fallback = 'zh-CN') {
  if (languages.has(target)) return languages.get(target)
  if (/[\p{Script=Hiragana}\p{Script=Katakana}]/u.test(text)) return 'ja-JP'
  if (/\p{Script=Hangul}/u.test(text)) return 'ko-KR'
  if (/\p{Script=Han}/u.test(text)) return 'zh-CN'
  if (/\p{Script=Latin}/u.test(text)) return 'en-US'
  return fallback
}

// Short utterances avoid truncation by speech engines. Split on punctuation or
// whitespace when possible, keeping surrogate pairs intact in long unbroken text.
export function speechChunks(text, locale) {
  const limit = locale.startsWith('en') ? 150 : 60
  const chunks = []
  let part = '', boundary = 0
  for (const char of text) {
    if (part.length >= limit) {
      const cut = boundary || part.length
      chunks.push(part.slice(0, cut).trim())
      part = part.slice(cut)
      boundary = 0
    }
    part += char
    if (/[\s,，、。！？；!?;]/u.test(char)) boundary = part.length
  }
  chunks.push(part.trim())
  return chunks.filter(Boolean)
}

// Share the output and loaded models across the selection menu and both
// translation buttons. Inactive readers must not stop a newer reader.
const players = new WeakMap()
const blocked = '浏览器未能播放声音，请允许此页面播放音频后重试。'

function playerFor(view) {
  let player = players.get(view)
  if (player) return player
  const AudioContext = view.AudioContext || view.webkitAudioContext
  const context = new AudioContext()
  player = { context, voices: createReaderVoices(view, context) }
  players.set(view, player)
  view.addEventListener('pagehide', () => {
    player.stop?.()
    player.voices.dispose()
    context.close()
    players.delete(view)
  }, { once: true })
  return player
}

// Request audio output in the click handler, before awaiting any model work.
async function enableOutput(context) {
  if (context.state === 'running') return
  let timer
  try {
    await Promise.race([
      context.resume(),
      new Promise((_, reject) => { timer = setTimeout(reject, 6000) }),
    ])
    if (context.state !== 'running') throw new Error()
  } catch {
    throw new Error(blocked)
  } finally {
    clearTimeout(timer)
  }
}

export function createReaderSpeech({ view = globalThis.window, onChange, onError }) {
  let current

  function stop() {
    if (!current) return
    const { player, source } = current
    current = null
    player.stop = null
    player.voices.cancel()
    source?.stop()
    onChange(false, false)
  }

  async function play(value, target) {
    const text = value?.trim()
    if (!text) return
    if (!view?.Worker || !(view.AudioContext || view.webkitAudioContext) || !view.WebAssembly) {
      onError('当前浏览器不支持内置语音，请使用新版 Chrome 或 Edge。')
      return
    }
    let player
    try {
      player = playerFor(view)
    } catch {
      onError(blocked)
      return
    }
    player.stop?.()
    const job = { player }
    current = job
    player.stop = stop
    onChange(true, true)
    const { context, voices } = player
    const locale = speechLocale(text, target)
    try {
      // Generate at most one chunk ahead while the previous clip is playing.
      let finished = enableOutput(context)
      for (const chunk of speechChunks(text, locale)) {
        const [buffer] = await Promise.all([voices.render(chunk, locale), finished])
        if (current !== job) return
        if (context.state !== 'running') throw new Error(blocked)
        const source = context.createBufferSource()
        source.buffer = buffer
        source.connect(context.destination)
        finished = new Promise(resolve => {
          source.onended = () => {
            source.disconnect()
            job.source = null
            resolve()
          }
        })
        source.start()
        job.source = source
        onChange(true, false)
      }
      await finished
      if (current === job) stop()
    } catch (error) {
      if (current !== job) return
      stop()
      onError(error.name === 'Error' ? error.message : blocked)
    }
  }
  return { play, stop }
}
