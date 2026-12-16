import assert from 'node:assert/strict'
import test from 'node:test'
import { createReaderSpeech, speechChunks, speechLocale } from './readerSpeech.js'

function fixture() {
  const workers = [], sources = [], errors = []
  const view = {
    WebAssembly,
    addEventListener(type, fn) { this[type] = fn },
    Worker: class {
      requests = []
      constructor(url) { this.url = url; workers.push(this) }
      terminate() { this.terminated = true }
      postMessage(data) { this.requests.push(data) }
      ready() { this.onmessage({ data: { type: 'sherpa-onnx-tts-ready' } }) }
      result(samples = [0.12, -0.18]) {
        this.onmessage({ data: { type: 'sherpa-onnx-tts-result', samples: new Float32Array(samples), sampleRate: 16000 } })
      }
    },
    AudioContext: class {
      state = 'suspended'
      destination = {}
      async resume() { this.state = 'running' }
      close() { this.state = 'closed' }
      createBuffer(channels, length, sampleRate) {
        const pcm = new Float32Array(length)
        return { sampleRate, getChannelData: () => pcm }
      }
      createBufferSource() {
        return {
          connect(destination) { this.destination = destination },
          disconnect() { this.destination = null },
          start() { assert.ok(this.destination); sources.push(this) },
          stop() { this.stopped = true; this.onended() },
        }
      }
    },
  }
  function button() {
    const states = []
    return {
      ...createReaderSpeech({
        view,
        onChange: (active, loading) => states.push(loading ? 'loading' : active ? 'playing' : 'idle'),
        onError: e => errors.push(e),
      }),
      states,
    }
  }
  return { view, workers, sources, errors, button }
}
const tick = () => new Promise(resolve => setImmediate(resolve))

test('source pronunciation uses script cues and translated speech follows the selected language', () => {
  assert.equal(speechLocale('Study'), 'en-US')
  assert.equal(speechLocale('学习 API 设计'), 'zh-CN')
  assert.equal(speechLocale('日本語を学ぶ'), 'ja-JP')
  assert.equal(speechLocale('공부하기'), 'ko-KR')
  assert.equal(speechLocale('2026', null, 'de-DE'), 'de-DE')
  for (const [target, locale] of [['简体中文', 'zh-CN'], ['English', 'en-US'], ['日本語', 'ja-JP'], ['한국어', 'ko-KR']]) {
    assert.equal(speechLocale('API', target), locale)
  }
})

test('a single English word plays real PCM without any OS voice and can be replayed locally', async () => {
  const { workers, sources, button, errors } = fixture()
  const speech = button()
  const playing = speech.play('  Study  ')
  const [worker] = workers
  assert.match(worker.url, /^\/assets\/reader-voices\/[\d.]+\/supertonic\//)
  assert.deepEqual(worker.requests, [])
  assert.deepEqual(speech.states, ['loading'])
  worker.ready()
  assert.equal(worker.requests[0].text, 'Study')
  assert.equal(worker.requests[0].genConfig.extra.lang, 'en')
  worker.result()
  await tick()
  assert.deepEqual(speech.states, ['loading', 'playing'])
  assert.equal(sources[0].buffer.sampleRate, 16000)
  assert.ok(sources[0].buffer.getChannelData(0)[0] > 0)
  sources[0].onended()
  await playing
  assert.equal(speech.states.at(-1), 'idle')
  const repeat = button().play('Study')
  await tick()
  assert.equal(workers.length, 1)
  assert.equal(worker.requests.length, 1)
  assert.equal(sources[1].buffer, sources[0].buffer)
  sources[1].onended()
  await repeat
  assert.deepEqual(errors, [])
})

test('translated speech uses the selected language and releases workers on pagehide', async () => {
  const { workers, sources, button, view, errors } = fixture()
  const speech = button()
  for (const [target, lang] of [['日本語', 'ja'], ['한국어', 'ko']]) {
    const playing = speech.play('API', target)
    const [worker] = workers
    if (!worker.requests.length) worker.ready()
    assert.equal(worker.requests.at(-1).genConfig.extra.lang, lang)
    worker.result()
    await tick()
    sources.at(-1).onended()
    await playing
  }
  assert.equal(workers.length, 1)
  view.pagehide()
  assert.ok(workers[0].terminated)
  assert.deepEqual(errors, [])
})

test('long texts prefetch one segment, play in order and stop without continuing', async () => {
  const { button, workers, sources, errors } = fixture()
  const value = Array.from({ length: 22 }, (_, i) => '第' + (i + 1) + '节是听力练习。').join('')
  const chunks = speechChunks(value, 'zh-CN')
  assert.ok(chunks.length > 2)
  assert.equal(chunks.join(''), value)
  assert.ok(chunks.every(part => part.endsWith('。')))
  const speech = button()
  const playing = speech.play(value)
  const [worker] = workers
  assert.match(worker.url, /\/matcha\//)
  worker.ready()
  assert.equal(worker.requests[0].text, chunks[0])
  assert.equal(worker.requests[0].type, 'generate')
  worker.result()
  await tick()
  assert.equal(sources.length, 1)
  assert.equal(worker.requests.length, 2)
  assert.equal(worker.requests[1].text, chunks[1])
  worker.result()
  await tick()
  assert.equal(sources.length, 1)
  sources[0].onended()
  await tick()
  assert.equal(sources.length, 2)
  assert.equal(worker.requests.length, 3)
  speech.stop()
  await playing
  assert.ok(worker.terminated)
  assert.equal(sources.length, 2)
  assert.equal(sources[1].stopped, true)
  assert.equal(speech.states.at(-1), 'idle')
  assert.deepEqual(errors, [])
  const emoji = 'a'.repeat(149) + '🌏' + 'b'.repeat(180)
  const parts = speechChunks(emoji, 'en-US')
  assert.equal(parts.join(''), emoji)
  assert.ok(parts.every(part => part.isWellFormed()))
})

test('a cancelled load or synthesis never talks over a newer request', async () => {
  const { button, workers, sources, errors } = fixture()
  const old = button(), latest = button()
  const load = old.play('Study')
  old.stop()
  workers[0].ready()
  await load
  assert.equal(workers[0].requests.length, 0)
  const first = old.play('Study')
  workers[1].ready()
  const second = latest.play('练习')
  assert.ok(workers[1].terminated)
  workers[1].result()
  workers[1].onerror()
  await first
  workers[2].ready()
  workers[2].result()
  await tick()
  old.stop()
  assert.equal(sources.length, 1)
  assert.ok(!sources[0].stopped)
  assert.equal(latest.states.at(-1), 'playing')
  sources[0].onended()
  await second
  assert.deepEqual(errors, [])
})

test('empty, silent and invalid waveforms are reported, never played', async () => {
  const { workers, sources, button, errors } = fixture()
  const speech = button()
  for (const samples of [[], [0, 0], [NaN, 1]]) {
    const playing = speech.play('Study')
    workers.at(-1).ready()
    workers.at(-1).result(samples)
    await playing
    assert.match(errors.at(-1), /语音/)
    assert.ok(workers.at(-1).terminated)
    assert.equal(speech.states.at(-1), 'idle')
  }
  assert.equal(sources.length, 0)
})

test('failed loads and denied playback leave the button ready for retry', async () => {
  const { workers, view, button, errors } = fixture()
  const speech = button()
  await speech.play('  ')
  assert.equal(workers.length, 0)
  const loading = speech.play('one')
  workers[0].onerror()
  await loading
  assert.match(errors[0], /加载失败/)
  view.pagehide()
  view.AudioContext.prototype.resume = async () => { throw new Error('disabled') }
  await speech.play('two')
  assert.match(errors[1], /允许/)
  assert.equal(speech.states.at(-1), 'idle')
  assert.ok(workers[1].terminated)
  delete view.Worker
  await speech.play('three')
  assert.match(errors[2], /不支持/)
})
