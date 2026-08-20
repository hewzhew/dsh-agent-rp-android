const portArg = process.argv.find(value => value.startsWith('--port='))
const urlArg = process.argv.find(value => value.startsWith('--url-prefix='))
const port = Number(portArg?.slice('--port='.length) ?? '9223')
const urlPrefix = urlArg?.slice('--url-prefix='.length) ?? 'http://127.0.0.1:'

const targets = await fetch(`http://127.0.0.1:${port}/json`, {
  signal: AbortSignal.timeout(5_000),
}).then(response => response.json())
const target = targets.find(candidate => candidate.type === 'page' && candidate.url.startsWith(urlPrefix))
if (target === undefined) throw new Error(`No WebView page starts with ${urlPrefix}`)

const socket = new WebSocket(target.webSocketDebuggerUrl)
await new Promise((resolve, reject) => {
  socket.onopen = resolve
  socket.onerror = reject
})
let nextId = 1
const pending = new Map()
let paused
const pausedEvent = new Promise(resolve => { paused = resolve })
socket.onmessage = event => {
  const message = JSON.parse(event.data)
  if (message.id !== undefined) {
    const operation = pending.get(message.id)
    if (operation === undefined) return
    pending.delete(message.id)
    if (message.error === undefined) operation.resolve(message.result)
    else operation.reject(new Error(message.error.message))
    return
  }
  if (message.method === 'Debugger.paused') paused(message.params)
}

function send(method, params = {}) {
  const id = nextId++
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      pending.delete(id)
      reject(new Error(`CDP ${method} timed out`))
    }, 10_000)
    pending.set(id, {
      resolve: value => { clearTimeout(timer); resolve(value) },
      reject: reason => { clearTimeout(timer); reject(reason) },
    })
    socket.send(JSON.stringify({ id, method, params }))
  })
}

function sourceExcerpt(source, location, radius = 600) {
  const lines = source.split('\n')
  let offset = 0
  for (let index = 0; index < location.lineNumber; index += 1) {
    offset += (lines[index]?.length ?? 0) + 1
  }
  offset += location.columnNumber
  return source.slice(Math.max(0, offset - radius), Math.min(source.length, offset + radius))
}

try {
  await send('Debugger.enable')
  await send('Debugger.pause')
  const state = await Promise.race([
    pausedEvent,
    new Promise((_, reject) => setTimeout(() => reject(new Error('Debugger pause timed out')), 10_000)),
  ])
  const sources = new Map()
  for (const frame of state.callFrames.slice(0, 40)) {
    if (sources.has(frame.location.scriptId)) continue
    const result = await send('Debugger.getScriptSource', { scriptId: frame.location.scriptId })
    sources.set(frame.location.scriptId, result.scriptSource)
  }
  process.stdout.write(`${JSON.stringify({
    reason: state.reason,
    callFrames: state.callFrames.slice(0, 40).map(frame => ({
      functionName: frame.functionName,
      url: frame.url,
      scriptId: frame.location.scriptId,
      lineNumber: frame.location.lineNumber + 1,
      columnNumber: frame.location.columnNumber + 1,
      sourceExcerpt: sourceExcerpt(sources.get(frame.location.scriptId) ?? '', frame.location),
    })),
  }, null, 2)}\n`)
  await send('Debugger.resume')
} finally {
  socket.close()
}
