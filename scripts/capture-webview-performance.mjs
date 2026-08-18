import process from 'node:process'

const args = new Set(process.argv.slice(2))
const portArg = process.argv.find((value) => value.startsWith('--port='))
const urlArg = process.argv.find((value) => value.startsWith('--url-prefix='))
const sessionListBytesArg = process.argv.find((value) => value.startsWith('--session-list-max-bytes='))
const sessionListMsArg = process.argv.find((value) => value.startsWith('--session-list-max-ms='))
const fcpMsArg = process.argv.find((value) => value.startsWith('--fcp-max-ms='))
const port = Number(portArg?.slice('--port='.length) ?? '9223')
const urlPrefix = urlArg?.slice('--url-prefix='.length) ?? 'http://127.0.0.1:'
const sessionListMaxBytes = sessionListBytesArg === undefined
  ? undefined
  : Number(sessionListBytesArg.slice('--session-list-max-bytes='.length))
const sessionListMaxMs = sessionListMsArg === undefined
  ? undefined
  : Number(sessionListMsArg.slice('--session-list-max-ms='.length))
const fcpMaxMs = fcpMsArg === undefined ? undefined : Number(fcpMsArg.slice('--fcp-max-ms='.length))

if (!Number.isInteger(port) || port < 1 || port > 65535) {
  throw new Error(`Invalid DevTools port: ${port}`)
}
for (const [name, value] of [
  ['session-list-max-bytes', sessionListMaxBytes],
  ['session-list-max-ms', sessionListMaxMs],
  ['fcp-max-ms', fcpMaxMs],
]) {
  if (value !== undefined && (!Number.isFinite(value) || value <= 0)) {
    throw new Error(`Invalid --${name}: ${value}`)
  }
}

const targets = await fetch(`http://127.0.0.1:${port}/json`).then((response) => {
  if (!response.ok) throw new Error(`DevTools target list returned HTTP ${response.status}`)
  return response.json()
})
const target = targets.find((candidate) =>
  candidate.type === 'page' && candidate.url.startsWith(urlPrefix),
)
if (!target) throw new Error(`No WebView page starts with ${urlPrefix}`)

class CdpClient {
  nextId = 1
  pending = new Map()
  eventWaiters = new Map()

  constructor(url) {
    this.socket = new WebSocket(url)
    this.socket.onmessage = (event) => {
      const message = JSON.parse(event.data)
      if (message.id) {
        const pending = this.pending.get(message.id)
        if (!pending) return
        this.pending.delete(message.id)
        if (message.error) pending.reject(new Error(message.error.message))
        else pending.resolve(message.result)
        return
      }
      const waiters = this.eventWaiters.get(message.method)
      if (!waiters) return
      this.eventWaiters.delete(message.method)
      for (const waiter of waiters) waiter.resolve(message.params)
    }
  }

  async open() {
    await new Promise((resolve, reject) => {
      this.socket.onopen = resolve
      this.socket.onerror = reject
    })
  }

  send(method, params = {}) {
    const id = this.nextId++
    return new Promise((resolve, reject) => {
      this.pending.set(id, { resolve, reject })
      this.socket.send(JSON.stringify({ id, method, params }))
    })
  }

  waitFor(method, timeoutMs) {
    return new Promise((resolve, reject) => {
      const waiters = this.eventWaiters.get(method) ?? []
      const timeout = setTimeout(() => {
        reject(new Error(`Timed out waiting for ${method}`))
      }, timeoutMs)
      waiters.push({
        resolve: (value) => {
          clearTimeout(timeout)
          resolve(value)
        },
      })
      this.eventWaiters.set(method, waiters)
    })
  }

  close() {
    this.socket.close()
  }
}

const client = new CdpClient(target.webSocketDebuggerUrl)
await client.open()

try {
  if (args.has('--reload')) {
    await client.send('Page.enable')
    await client.send('Network.enable')
    await client.send('Network.setCacheDisabled', { cacheDisabled: true })
    await client.send('Page.addScriptToEvaluateOnNewDocument', {
      source: `
        globalThis.__dshMobilePerf = { longTasks: [], lcp: null };
        try {
          new PerformanceObserver((list) => {
            globalThis.__dshMobilePerf.longTasks.push(
              ...list.getEntries().map((entry) => entry.toJSON()),
            );
          }).observe({ type: 'longtask', buffered: true });
          new PerformanceObserver((list) => {
            globalThis.__dshMobilePerf.lcp = list.getEntries().at(-1)?.toJSON() ?? null;
          }).observe({ type: 'largest-contentful-paint', buffered: true });
        } catch {}
      `,
    })
    const loaded = client.waitFor('Page.loadEventFired', 30_000)
    await client.send('Page.reload', { ignoreCache: true })
    await loaded
    await new Promise((resolve) => setTimeout(resolve, 500))
  }

  const expression = `(() => {
    const navigation = performance.getEntriesByType('navigation')[0]?.toJSON() ?? null;
    const resources = performance.getEntriesByType('resource')
      .map((entry) => ({
        name: entry.name,
        initiatorType: entry.initiatorType,
        duration: entry.duration,
        startTime: entry.startTime,
        responseStart: entry.responseStart,
        responseEnd: entry.responseEnd,
        transferSize: entry.transferSize,
        encodedBodySize: entry.encodedBodySize,
        decodedBodySize: entry.decodedBodySize,
      }))
      .sort((left, right) => right.duration - left.duration);
    const paints = performance.getEntriesByType('paint').map((entry) => entry.toJSON());
    return {
      capturedAt: new Date().toISOString(),
      url: location.href,
      readyState: document.readyState,
      navigation,
      paints,
      resources: resources.slice(0, 30),
      criticalResources: resources.filter((entry) =>
        entry.name.includes('/api/session.list')
        || entry.name.includes('/plugins/@dsh-external/dsh-agent-rp/client.js')
      ),
      resourceCount: resources.length,
      diagnostics: globalThis.__dshMobilePerf ?? null,
      bodyTextPrefix: document.body?.innerText.slice(0, 160) ?? '',
    };
  })()`
  const evaluated = await client.send('Runtime.evaluate', {
    expression,
    returnByValue: true,
  })
  if (evaluated.exceptionDetails) {
    throw new Error(evaluated.exceptionDetails.text)
  }
  const result = evaluated.result.value
  process.stdout.write(`${JSON.stringify(result, null, 2)}\n`)
  const sessionList = result.criticalResources.filter((entry) => entry.name.includes('/api/session.list'))
  if ((sessionListMaxBytes !== undefined || sessionListMaxMs !== undefined) && sessionList.length === 0) {
    throw new Error('No session.list resource timing was captured')
  }
  if (sessionListMaxBytes !== undefined) {
    const largest = Math.max(...sessionList.map((entry) => entry.encodedBodySize))
    if (largest > sessionListMaxBytes) {
      throw new Error(`session.list encoded body ${largest} bytes exceeds ${sessionListMaxBytes}`)
    }
  }
  if (sessionListMaxMs !== undefined) {
    const slowest = Math.max(...sessionList.map((entry) => entry.duration))
    if (slowest > sessionListMaxMs) {
      throw new Error(`session.list duration ${slowest}ms exceeds ${sessionListMaxMs}ms`)
    }
  }
  if (fcpMaxMs !== undefined) {
    const fcp = result.paints.find((entry) => entry.name === 'first-contentful-paint')?.startTime
    if (fcp === undefined) throw new Error('No first-contentful-paint timing was captured')
    if (fcp > fcpMaxMs) throw new Error(`first-contentful-paint ${fcp}ms exceeds ${fcpMaxMs}ms`)
  }
} finally {
  client.close()
}
