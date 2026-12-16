import { getDocument, GlobalWorkerOptions } from 'pdfjs-dist'
import workerUrl from 'pdfjs-dist/build/pdf.worker.min.mjs?url'
import { pdfOutlineCache, readPdfBookmarks } from './pdfBookmarks.js'
import { generatePdfOutline } from './pdfOutline.js'

// Keep the version suffix to bypass older, immutable responses served with
// an invalid MIME type for .mjs files.
GlobalWorkerOptions.workerSrc = `${workerUrl}?v=mjs-mime-fix`

export function openReaderPdf(url) {
  return getDocument({ url, withCredentials: false })
}

// When the user went directly to MD, avoid mounting a hidden canvas reader or
// saving a new PDF reading position just to get the outline.
export async function readPdfIndex(fileId, url, options) {
  const { signal } = options
  signal.throwIfAborted()
  const task = openReaderPdf(url)
  let closing
  const close = () => { closing ??= task.destroy() }
  signal.addEventListener('abort', close, { once: true })
  try {
    const pdf = await task.promise
    const bookmarks = await readPdfBookmarks(pdf)
    signal.throwIfAborted()
    const cache = pdfOutlineCache(fileId, pdf)
    let generatedOutline = cache.read()
    if (!bookmarks.length && !generatedOutline.length) {
      generatedOutline = await generatePdfOutline(pdf, options)
      signal.throwIfAborted()
      cache.write(generatedOutline)
    }
    return { bookmarks, generatedOutline }
  } finally {
    signal.removeEventListener('abort', close)
    close()
    await closing
  }
}
