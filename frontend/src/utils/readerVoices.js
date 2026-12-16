const voiceRoot = '/assets/reader-voices/2.0.4/'
const loadError = '内置语音包加载失败，请刷新页面后重试，或检查浏览器是否支持 WebAssembly SIMD。'
const synthesisError = '没有合成出可播放的语音，请尝试选择较短的文字。'

// The two models use different sample rates and output levels. Keep headroom
// for peaks and reject invalid/silent output before reporting playback.
function audioBuffer(context, { samples, sampleRate }) {
  if (!samples?.length || !Number.isFinite(sampleRate) || sampleRate <= 0) throw new Error(synthesisError)
  let peak = 0, power = 0
  for (const sample of samples) {
    peak = Math.max(peak, Math.abs(sample))
    power += sample * sample
  }
  const rms = Math.sqrt(power / samples.length)
  if (!Number.isFinite(rms) || rms < 0.0001) throw new Error(synthesisError)
  const gain = Math.min(0.93 / peak, 0.12 / rms)
  const buffer = context.createBuffer(1, samples.length, sampleRate)
  const channel = buffer.getChannelData(0)
  for (let i = 0; i < samples.length; i++) channel[i] = samples[i] * gain
  return buffer
}

// One active reader per window. The bundled sherpa worker doesn't echo request
// IDs, so we only ever have one request in flight and discard a busy worker
// when interrupted. Idle models are reused for repeat listens, then released.
export function createReaderVoices(view, context) {
  const models = new Map()
  let pending

  function discard(model, message) {
    if (models.get(model.name) !== model) return
    models.delete(model.name)
    model.worker.terminate()
    clearTimeout(model.timer)
    if (pending?.model === model) {
      pending.reject(new Error(message))
      pending = null
    }
  }

  function load(name) {
    const worker = new view.Worker(voiceRoot + name + '/sherpa-onnx-tts.worker.js')
    const model = { name, worker, ready: false }
    models.set(name, model)
    worker.onerror = worker.onmessageerror = () => discard(model, loadError)
    worker.onmessage = ({ data }) => {
      if (data.type === 'error') return discard(model, model.ready ? synthesisError : loadError)
      if (pending?.model !== model) return
      if (data.type === 'sherpa-onnx-tts-ready') {
        model.ready = true
        send()
      } else if (data.type === 'sherpa-onnx-tts-result') {
        try {
          const buffer = audioBuffer(context, data)
          model.last = { key: pending.key, buffer }
          pending.resolve(buffer)
          pending = null
          clearTimeout(model.timer)
          model.timer = setTimeout(() => discard(model), 120_000)
          model.timer.unref?.()
        } catch {
          discard(model, synthesisError)
        }
      }
    }
    return model
  }

  function send() {
    const { model, text, lang } = pending
    clearTimeout(model.timer)
    model.timer = setTimeout(() => discard(model, '本地语音合成超时，请缩短选文后重试。'), 60_000)
    try {
      model.worker.postMessage(model.name === 'matcha'
        ? { type: 'generate', text, sid: 0, speed: 1 }
        : { type: 'generateWithConfig', text, genConfig: { sid: 0, speed: 1, numSteps: 5, extra: { lang } } })
    } catch {
      discard(model, synthesisError)
    }
  }

  function render(text, locale) {
    // Matcha's Chinese lexicon can miss standalone English words.
    let lang = locale.slice(0, 2)
    if (lang === 'zh' && !/\p{Script=Han}/u.test(text) && /\p{Script=Latin}/u.test(text)) lang = 'en'
    const name = lang === 'zh' ? 'matcha' : 'supertonic'
    const key = lang + ':' + text
    return new Promise((resolve, reject) => {
      let model
      try {
        model = models.get(name) ?? load(name)
      } catch {
        return reject(new Error(loadError))
      }
      if (model.last?.key === key) return resolve(model.last.buffer)
      pending = { model, key, text, lang, resolve, reject }
      clearTimeout(model.timer)
      if (model.ready) send()
      else model.timer = setTimeout(() => discard(model, loadError), 120_000)
    })
  }

  return {
    render,
    cancel() { if (pending) discard(pending.model, '已停止发音') },
    dispose() { for (const model of models.values()) discard(model, '已停止发音') },
  }
}
