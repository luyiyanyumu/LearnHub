import test from 'node:test'
import assert from 'node:assert/strict'
import { createBackendMonitor, backendDown, backendDownReason, isLinkError, markBackendDown, markBackendUp } from './connectionState.js'

/** 模块级 ref 是单例，测试之间必须显式复位，避免互相污染 */
function reset() {
  backendDown.value = false
  backendDownReason.value = ''
}

test('初始状态是「链路正常」且没有降级原因', () => {
  reset()
  assert.equal(backendDown.value, false)
  assert.equal(backendDownReason.value, '')
})

test('markBackendDown 置为 down 并记录原始原因，供横幅展示"为什么"', () => {
  reset()
  const err = new Error('connect ECONNREFUSED 127.0.0.1:8080')
  err.code = 'ECONNREFUSED'
  markBackendDown(err)
  assert.equal(backendDown.value, true)
  assert.equal(backendDownReason.value, 'connect ECONNREFUSED 127.0.0.1:8080')
})

test('markBackendDown 拿到没有 message 的错误时回落到「网络错误」而不是空字符串', () => {
  reset()
  markBackendDown({})
  assert.equal(backendDown.value, true)
  assert.equal(backendDownReason.value, '网络错误')
  reset()
  markBackendDown(undefined)
  assert.equal(backendDownReason.value, '网络错误')
})

test('markBackendUp 把状态恢复成正常并清空原因（横幅随即消失）', () => {
  reset()
  markBackendDown(new Error('boom'))
  assert.equal(backendDown.value, true)
  markBackendUp()
  assert.equal(backendDown.value, false)
  assert.equal(backendDownReason.value, '')
})

test('链路已经正常时再调 markBackendUp 不产生任何变化（拦截器每次成功都会调它，必须廉价）', () => {
  reset()
  backendDownReason.value = '上一次的旧原因'
  markBackendUp()
  assert.equal(backendDown.value, false)
  // 源码在 backendDown 为 false 时提前 return，旧原因不会被顺手改写。
  assert.equal(backendDownReason.value, '上一次的旧原因')
  reset()
})

test('isLinkError：没有 response 的错误算链路层（连接被拒/超时/代理挂了）', () => {
  assert.equal(isLinkError(new Error('Network Error')), true)
  assert.equal(isLinkError({ message: 'timeout of 60000ms exceeded', code: 'ECONNABORTED' }), true)
  assert.equal(isLinkError({ request: {} }), true)
})

test('isLinkError：明确标记的长写入等待超时不证明后端离线', () => {
  for (const code of ['ECONNABORTED', 'ETIMEDOUT']) {
    const error = { code, message: '合成操作可能仍在后台执行', config: { serverMayContinueOnTimeout: true } }
    assert.equal(isLinkError(error), false, code)
    assert.equal(isLinkError({ ...error, config: {} }), true, `${code} without the explicit marker`)
    assert.equal(isLinkError({ ...error, config: { serverMayContinueOnTimeout: false } }), true, `${code} with marker disabled`)
  }
})

test('isLinkError：长任务标记不能隐藏真实网络故障或代理故障', () => {
  const config = { serverMayContinueOnTimeout: true }
  for (const code of ['ERR_NETWORK', 'ECONNREFUSED', 'ENOTFOUND']) {
    assert.equal(isLinkError({ code, message: '合成连接失败', config }), true, code)
  }
  for (const status of [502, 503, 504]) {
    assert.equal(isLinkError({ code: 'ERR_BAD_RESPONSE', response: { status }, config }), true, `status=${status}`)
  }
})

test('isLinkError：4xx 是业务失败，不拉全局横幅', () => {
  for (const status of [400, 401, 403, 404, 422]) {
    assert.equal(isLinkError({ response: { status } }), false, `status=${status} 不应判为链路错误`)
  }
})

test('单个业务接口出错、取消和空值不会触发断连检查', () => {
  for (const err of [null, undefined, { response: { status: 500 } }, { code: 'ERR_CANCELED' }, { name: 'AbortError' }]) {
    assert.equal(isLinkError(err), false)
  }
})

function monitor(probe) {
  reset()
  const queue = new Set()
  const api = createBackendMonitor({
    probe,
    schedule(fn, delay) {
      const task = { fn, delay }
      queue.add(task)
      return task
    },
    cancel(task) { queue.delete(task) },
  })
  api.start()
  return {
    ...api, queue,
    tick(delay) {
      assert.equal(queue.size, 1)
      const [task] = queue
      assert.equal(task.delay, delay)
      queue.delete(task)
      return task.fn()
    },
  }
}

test('定时探活首次失败不提示，再次失败才显示横幅，后端恢复自动撤销', async () => {
  const outcomes = [false, false, false, true, true]
  const state = monitor(async () => outcomes.shift())
  await state.tick(30000)
  assert.equal(backendDown.value, false)
  await state.tick(1500)
  assert.equal(backendDown.value, true)
  await state.tick(5000)
  assert.equal(backendDown.value, true)
  await state.tick(5000)
  assert.equal(backendDown.value, false)
  assert.equal(backendDownReason.value, '')
  await state.tick(30000)
  state.stop()
  assert.equal(state.queue.size, 0)
})

test('突发代理错误共享一次探测，正常响应能取消确认，迟到的失败不能覆盖恢复', async () => {
  let count = 0, finish
  const state = monitor(() => {
    count++
    return new Promise(resolve => { finish = resolve })
  })
  const check = state.suspect()
  assert.equal(state.check(), check)
  state.suspect()
  assert.equal(count, 1)
  finish(false)
  await check
  state.suspect()
  assert.equal(count, 1)
  const confirm = state.tick(1500)
  state.reachable()
  finish(false)
  await confirm
  assert.equal(backendDown.value, false)
  const pending = state.tick(30000)
  state.stop()
  finish(false)
  await pending
  assert.equal(state.queue.size, 0)
})

test('探测绕开业务拦截器，不能被代理静态页或缓存的响应骗过', async t => {
  const fetch = globalThis.fetch
  const calls = []
  globalThis.fetch = async (url, options) => {
    calls.push({ url, options })
    if (calls.length === 1) throw Error('合成网络故障')
    if (calls.length === 2) return new Response('<html></html>')
    return Response.json({ code:200, data:'ok' })
  }
  const state = monitor()
  t.after(() => { state.stop(); globalThis.fetch = fetch; reset() })
  await state.suspect()
  assert.equal(backendDown.value, false)
  await state.tick(1500)
  assert.equal(backendDown.value, true)
  await state.check()
  assert.equal(backendDown.value, false)
  assert.equal(calls.length, 3)
  for (const { url, options } of calls) {
    assert.equal(url, '/api/health')
    assert.equal(options.cache, 'no-store')
    assert.ok(options.signal instanceof AbortSignal)
  }
})
