import { execFile } from 'node:child_process'
import { createHash } from 'node:crypto'
import { createReadStream, createWriteStream } from 'node:fs'
import { copyFile, mkdir, mkdtemp, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { pipeline } from 'node:stream/promises'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { promisify } from 'node:util'

const version = '2.0.4'
const directory = `assets/reader-voices/${version}`
const files = [
  'sherpa-onnx-tts.js',
  'sherpa-onnx-tts.worker.js',
  'sherpa-onnx-wasm-main-tts.data',
  'sherpa-onnx-wasm-main-tts.js',
  'sherpa-onnx-wasm-main-tts.wasm',
]
// Archive digests are pinned to the release. The second digest covers only the
// five runtime files above, in order, so incomplete local caches can be repaired.
const packs = {
  matcha: {
    name: 'matcha-icefall-zh-en',
    archive: '115a58fe6038a97f8d0c6200ce345c9577a574514bd8b6f173acf5f40d595c5b',
    runtime: '5a261610cd00149e097960b9e043d3e981483c994f58947767813da5d3969c40',
  },
  supertonic: {
    name: 'sherpa-onnx-supertonic-3',
    suffix: '-tts-int8-2026-05-11',
    archive: 'e936ed0f02fb596ba75882eedda5640252eb43058906fbdcafbd4c73d09901f3',
    runtime: 'e7b5658e656ec3e962002ea6efea6d4a36c321071f9eddb2896c7094d9964225',
  },
}

async function digest(paths) {
  const hash = createHash('sha256')
  for (const path of paths) {
    for await (const chunk of createReadStream(path)) hash.update(chunk)
  }
  return hash.digest('hex')
}

async function preparePack(publicDir, key) {
  const pack = packs[key]
  const dest = join(publicDir, directory, key)
  try {
    if (await digest(files.map(name => join(dest, name))) === pack.runtime) return
  } catch (error) {
    if (error.code !== 'ENOENT') throw error
  }

  const temp = await mkdtemp(join(tmpdir(), 'learnhub-voice-'))
  try {
    const folder = `sherpa-onnx-wasm-simd-${version}-${pack.name}${pack.suffix ?? ''}`
    const offline = process.env.LEARNHUB_VOICE_ARCHIVES
    const archive = join(offline || temp, `${pack.name}.tar.bz2`)
    console.log(`[reader-voices] Preparing ${key} ${version}`)
    if (!offline) {
      const url = `https://github.com/k2-fsa/sherpa-onnx/releases/download/v${version}/${folder}.tar.bz2`
      const response = await fetch(url, { signal: AbortSignal.timeout(300_000) })
      if (!response.ok) throw new Error(`${url} returned HTTP ${response.status}`)
      await pipeline(response.body, createWriteStream(archive))
    }
    if (await digest([archive]) !== pack.archive) throw new Error(`Invalid SHA256 for ${archive}`)
    await promisify(execFile)('tar', [
      '-xjf', archive, '-C', temp, ...files.map(name => `./${folder}/${name}`),
    ], { windowsHide: true })
    const paths = files.map(name => join(temp, folder, name))
    if (await digest(paths) !== pack.runtime) throw new Error(`Incomplete ${key} voice pack`)
    await mkdir(dest, { recursive: true })
    await Promise.all(files.map((name, index) => copyFile(paths[index], join(dest, name))))
  } finally {
    await rm(temp, { recursive: true, force: true })
  }
}

export function prepareReaderVoices(publicDir) {
  return Promise.all(Object.keys(packs).map(key => preparePack(publicDir, key)))
}

export function readerVoices() {
  return {
    name: 'learnhub-reader-voices',
    async configResolved(config) {
      if (config.command === 'build') await prepareReaderVoices(config.publicDir)
    },
    configureServer(server) {
      // Vite indexes public/ at startup. Serve the first request directly, too,
      // since it may be the request that materializes the pack on disk.
      const pending = new Map()
      server.middlewares.use(`/${directory}/`, async (req, res, next) => {
        const [, key, file, extra] = req.url.split('?')[0].split('/')
        if (!Object.hasOwn(packs, key) || !files.includes(file) || extra !== undefined) return next()
        try {
          if (!pending.has(key)) pending.set(key, preparePack(server.config.publicDir, key))
          await pending.get(key)
        } catch (err) {
          pending.delete(key)
          return next(err)
        }
        res.setHeader('Content-Type', file.endsWith('.js') ? 'text/javascript'
          : file.endsWith('.wasm') ? 'application/wasm' : 'application/octet-stream')
        createReadStream(join(server.config.publicDir, directory, key, file)).on('error', next).pipe(res)
      })
    },
  }
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
  await prepareReaderVoices(fileURLToPath(new URL('../public/', import.meta.url)))
}
