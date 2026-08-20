import assert from 'node:assert/strict'
import { mkdir, readFile } from 'node:fs/promises'
import { basename, extname, resolve } from 'node:path'

function argument(name, fallback) {
  const index = process.argv.indexOf(name)
  const value = index < 0 ? fallback : process.argv[index + 1]
  if (value === undefined || value.startsWith('--')) throw new Error(`Missing ${name}`)
  return value
}

function optionalArgument(name) {
  const index = process.argv.indexOf(name)
  if (index < 0) return undefined
  const value = process.argv[index + 1]
  if (value === undefined || value.startsWith('--')) throw new Error(`Missing ${name}`)
  return value
}

const origin = new URL(argument('--origin', 'http://127.0.0.1:3092/'))
const devToolsPort = Number(argument('--port', '9223'))
const presetArgument = optionalArgument('--preset')
const cardArgument = optionalArgument('--card')
const presetPath = presetArgument === undefined ? undefined : resolve(presetArgument)
const cardPath = cardArgument === undefined ? undefined : resolve(cardArgument)
const workspacePath = resolve(argument('--workspace'))
const scriptIndexValue = argument('--script-index', '')
const scriptIndex = scriptIndexValue === '' ? undefined : Number(scriptIndexValue)
const runCount = Number(argument('--runs', '2'))
const observationWindowMs = Number(argument('--observation-ms', '500'))
const summaryOnly = process.argv.includes('--summary')
const skipEntryInitializer = process.argv.includes('--skip-entry-initializer')
const allowPendingPermissions = process.argv.includes('--allow-pending-permissions')
if (origin.protocol !== 'http:' || origin.hostname !== '127.0.0.1' || origin.pathname !== '/') {
  throw new Error(`Live preset origin must be an HTTP 127.0.0.1 root: ${origin.href}`)
}
if (!Number.isInteger(devToolsPort) || devToolsPort < 1 || devToolsPort > 65535) {
  throw new Error(`Invalid DevTools port: ${devToolsPort}`)
}
if (scriptIndex !== undefined && (!Number.isInteger(scriptIndex) || scriptIndex < 0)) {
  throw new Error(`Invalid Tavern Helper script index: ${scriptIndexValue}`)
}
if (skipEntryInitializer && scriptIndex === undefined) {
  throw new Error('--skip-entry-initializer requires --script-index')
}
if (scriptIndex !== undefined && presetPath === undefined) {
  throw new Error('--script-index requires --preset')
}
if (presetPath === undefined && cardPath === undefined) {
  throw new Error('Pass --card, --preset, or both')
}
if (!Number.isInteger(runCount) || runCount < 1 || runCount > 10) {
  throw new Error(`Invalid run count: ${runCount}`)
}
if (!Number.isFinite(observationWindowMs) || observationWindowMs < 0 || observationWindowMs > 10_000) {
  throw new Error(`Invalid observation window: ${observationWindowMs}`)
}

const preset = presetPath === undefined ? undefined : JSON.parse(await readFile(presetPath, 'utf8'))
await mkdir(workspacePath, { recursive: true })
const presetScripts = preset?.extensions?.tavern_helper?.scripts ?? []
if (scriptIndex !== undefined) {
  assert.ok(scriptIndex < presetScripts.length, `The preset has no Tavern Helper script ${scriptIndex}`)
  preset.extensions.tavern_helper.scripts = presetScripts.map((script, index) => {
    if (index !== scriptIndex) return { ...script, enabled: false }
    if (!skipEntryInitializer) return { ...script, enabled: true }
    const sourceMap = script.content.lastIndexOf('//# sourceMappingURL=')
    const initializer = script.content.lastIndexOf('$(()=>{', sourceMap)
    assert.ok(initializer >= 0 && sourceMap > initializer,
      `Tavern Helper script ${scriptIndex} has no trailing ready initializer`)
    return {
      ...script,
      enabled: true,
      content: `${script.content.slice(0, initializer)}window.__dshDiagnosticInitializerSkipped=true;\n${script.content.slice(sourceMap)}`,
    }
  })
}

function delay(milliseconds) {
  return new Promise(resolveDelay => setTimeout(resolveDelay, milliseconds))
}

async function requestJson(path, options = {}) {
  const headers = {
    accept: 'application/json',
    origin: origin.origin,
    ...(options.headers ?? {}),
  }
  let body
  if ('json' in options) {
    headers['content-type'] = 'application/json'
    body = JSON.stringify(options.json)
  } else if ('body' in options) {
    body = options.body
  }
  const response = await fetch(new URL(path, origin), {
    method: options.method ?? 'GET',
    headers,
    body,
    redirect: 'error',
    signal: AbortSignal.timeout(30_000),
  })
  const text = await response.text()
  if (!response.ok) throw new Error(`${options.method ?? 'GET'} ${path} returned ${response.status}: ${text}`)
  assert.match(response.headers.get('content-type') ?? '', /^application\/json(?:;|$)/u)
  return JSON.parse(text)
}

async function rpc(method, payload) {
  const envelope = await requestJson(`/api/${method}`, {
    method: 'POST',
    json: {
      type: 'client-request',
      rpcId: `live-tavern-preset-${method}-${Date.now()}`,
      method,
      payload,
    },
  })
  if (envelope.result?.ok !== true) {
    throw new Error(`${method} failed: ${envelope.result?.error?.message ?? 'unknown RPC failure'}`)
  }
  return envelope.result.value
}

const syntheticCard = {
  spec: 'chara_card_v2',
  spec_version: '2.0',
  data: {
    name: 'Android Tavern runtime probe',
    description: 'Synthetic character for live preset verification.',
    personality: 'Deterministic.',
    scenario: 'Runtime verification.',
    first_mes: 'The live Tavern runtime probe is ready.',
    mes_example: '',
    creator_notes: '',
    system_prompt: '',
    post_history_instructions: '',
    alternate_greetings: [],
    tags: ['smoke'],
    creator: 'dsh-android',
    character_version: '1.0',
    extensions: {},
  },
}
let importedCharacter
if (cardPath === undefined) {
  importedCharacter = await requestJson(
    '/api/agent-rp/characters/import?filename=android-tavern-runtime-probe.json',
    { method: 'POST', json: syntheticCard },
  )
} else {
  const extension = extname(cardPath).toLocaleLowerCase()
  const contentType = extension === '.png' ? 'image/png'
    : extension === '.charx' ? 'application/zip' : extension === '.json' ? 'application/json' : undefined
  if (contentType === undefined) throw new Error(`Unsupported Character Card extension: ${extension}`)
  importedCharacter = await requestJson(
    `/api/agent-rp/characters/import?filename=${encodeURIComponent(basename(cardPath))}`,
    {
      method: 'POST',
      headers: { 'content-type': contentType },
      body: await readFile(cardPath),
    },
  )
}
assert.match(importedCharacter.entry?.id ?? '', /^card-[a-f0-9]{32}$/u)
const characterId = importedCharacter.entry.id

let presetId
if (presetPath !== undefined) {
  const importedPreset = await requestJson(
    `/api/agent-rp/presets?filename=${encodeURIComponent(basename(presetPath))}`,
    { method: 'POST', json: preset },
  )
  assert.match(importedPreset.entry?.id ?? '', /^[a-z0-9-]{8,80}$/u)
  presetId = importedPreset.entry.id
}

const preflight = await requestJson('/api/agent-rp/tavern-preflight', {
  method: 'POST',
  json: {
    format: 0,
    characterId,
    ...(presetId === undefined ? {} : { presetId }),
    scriptApprovals: [],
  },
})
assert.equal(preflight.failed, 0, 'Tavern preflight has resolution failures')
assert.equal(preflight.permissionRequired, 0, 'Tavern preflight requires resource approval')
const expectedScripts = preflight.scripts
assert.ok(expectedScripts > 0, 'The selected card and preset have no enabled Tavern Helper scripts')

const workspace = await rpc('workspace.create', { path: workspacePath })
assert.match(workspace.workspace?.workspaceId ?? '', /\S/u)
const sourceSession = await rpc('session.create', { workspaceId: workspace.workspace.workspaceId })
assert.match(sourceSession.sessionId ?? '', /\S/u)

async function createRoleplaySession() {
  const launched = await requestJson('/api/agent-rp/sessions', {
    method: 'POST',
    json: {
      format: 0,
      sourceSessionId: sourceSession.sessionId,
      kind: 'character',
      characterId,
      greetingIndex: 0,
      ...(presetId === undefined ? {} : { presetId }),
    },
  })
  assert.match(launched.sessionId ?? '', /\S/u)
  return launched.sessionId
}

const sessionIds = []
for (let index = 0; index < runCount; index += 1) sessionIds.push(await createRoleplaySession())

let currentOperation = 'initial setup'
class CdpClient {
  nextId = 1
  pending = new Map()
  listeners = new Set()

  constructor(url) {
    this.socket = new WebSocket(url)
    this.socket.onmessage = event => {
      const message = JSON.parse(event.data)
      if (message.id !== undefined) {
        const pending = this.pending.get(message.id)
        if (pending === undefined) return
        this.pending.delete(message.id)
        if (message.error === undefined) pending.resolve(message.result)
        else pending.reject(new Error(
          `CDP ${pending.method} failed during ${currentOperation}: ${message.error.message}`,
        ))
        return
      }
      for (const listener of this.listeners) listener(message)
    }
  }

  async open() {
    await new Promise((resolveOpen, reject) => {
      this.socket.onopen = resolveOpen
      this.socket.onerror = reject
    })
  }

  send(method, params = {}, timeoutMs = 15_000) {
    const id = this.nextId++
    return new Promise((resolveResult, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id)
        reject(new Error(`CDP ${method} timed out during ${currentOperation}`))
      }, timeoutMs)
      this.pending.set(id, {
        method,
        resolve: value => { clearTimeout(timer); resolveResult(value) },
        reject: reason => { clearTimeout(timer); reject(reason) },
      })
      this.socket.send(JSON.stringify({ id, method, params }))
    })
  }

  listen(listener) {
    this.listeners.add(listener)
  }

  close() {
    this.socket.close()
  }
}

async function evaluate(client, expression, timeoutMs = 15_000, awaitPromise = false) {
  const result = await client.send('Runtime.evaluate', {
    expression,
    awaitPromise,
    returnByValue: true,
  }, timeoutMs)
  if (result.exceptionDetails !== undefined) {
    throw new Error(result.exceptionDetails.exception?.description ?? result.exceptionDetails.text)
  }
  return result.result?.value
}

async function waitFor(client, expression, label, timeoutMs = 30_000) {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    if (await evaluate(client, expression, Math.max(15_000, timeoutMs)) === true) return
    await delay(100)
  }
  const diagnostic = await evaluate(client, `JSON.stringify({
    body: document.body?.innerText?.slice(0, 500),
    compatibility: globalThis.__dshAgentRpCompatibilitySnapshot?.(),
    tavern: [...document.querySelectorAll('[data-agent-rp-tavern-total]')].map(element => ({ ...element.dataset })),
  })`)
  throw new Error(`Timed out waiting for ${label}: ${diagnostic}`)
}

const targets = await fetch(`http://127.0.0.1:${devToolsPort}/json`, {
  signal: AbortSignal.timeout(5_000),
}).then(response => response.json())
const target = targets.find(candidate => candidate.type === 'page' && candidate.url.startsWith(origin.href))
if (target === undefined) throw new Error(`No WebView page starts with ${origin.href}`)

const client = new CdpClient(target.webSocketDebuggerUrl)
await client.open()
const signals = []
let activeRun
client.listen(message => {
  if (activeRun === undefined) return
  if (message.method === 'Runtime.exceptionThrown') {
    signals.push({
      run: activeRun,
      kind: 'exception',
      text: message.params?.exceptionDetails?.exception?.description ?? message.params?.exceptionDetails?.text,
    })
  }
  if (message.method === 'Log.entryAdded' && message.params?.entry?.level === 'error') {
    signals.push({ run: activeRun, kind: 'log', text: message.params.entry.text, url: message.params.entry.url })
  }
  if (message.method === 'Network.requestWillBeSent') {
    const url = new URL(message.params.request.url)
    if ((url.protocol === 'http:' || url.protocol === 'https:')
      && url.hostname !== '127.0.0.1' && url.hostname !== 'localhost') {
      signals.push({ run: activeRun, kind: 'external-request', url: url.href })
    }
  }
})

try {
  await client.send('Runtime.enable')
  await client.send('Log.enable')
  await client.send('Network.enable')
  await client.send('Page.enable')
  await client.send('Page.addScriptToEvaluateOnNewDocument', { source: `
    globalThis.__DSH_LIVE_TAVERN_PERF__ = { longTasks: [], tavernMessages: [] }
    addEventListener('message', event => {
      const message = event.data
      if (message?.source !== 'dsh-agent-rp-tavern-script') return
      if (message.action !== 'runtime-error' && message.action !== 'ready') return
      globalThis.__DSH_LIVE_TAVERN_PERF__.tavernMessages.push({
        action: message.action,
        scriptId: String(message.scriptId ?? ''),
        value: String(message.value ?? '').slice(0, 16_000),
      })
    })
    try {
      new PerformanceObserver(list => {
        globalThis.__DSH_LIVE_TAVERN_PERF__.longTasks.push(
          ...list.getEntries().map(entry => ({
            name: entry.name,
            startTime: entry.startTime,
            duration: entry.duration,
          })),
        )
      }).observe({ type: 'longtask', buffered: true })
    } catch {}
    Object.defineProperty(globalThis, '__DSH_MODULES__', {
      configurable: true,
      set(value) {
        Object.defineProperty(globalThis, '__DSH_MODULES__', {
          configurable: true, enumerable: true, value, writable: true,
        })
        const RegistryService = value?.seed?.get('@deepseek-ai/cordis')?.RegistryService
        const prototype = RegistryService?.prototype
        if (prototype === undefined || prototype.__dshLivePresetWrapped === true
          || typeof prototype.plugin !== 'function') return
        const plugin = prototype.plugin
        Object.defineProperty(prototype, '__dshLivePresetWrapped', { value: true })
        prototype.plugin = function (...args) {
          globalThis.__DSH_SMOKE_CONTEXT__ ??= this.ctx
          return plugin.apply(this, args)
        }
      },
    })
  ` })
  await client.send('Page.reload', { ignoreCache: false })
  await waitFor(client, 'globalThis.__DSH_SMOKE_CONTEXT__ !== undefined', 'the live DSH client context')
  await waitFor(client, `(() => {
    const ctx = globalThis.__DSH_SMOKE_CONTEXT__
    return (ctx?.get?.('sessions') ?? ctx?.root?.get?.('sessions') ?? ctx?.sessions) !== undefined
  })()`, 'the live DSH sessions service')

  async function measure(sessionId, label) {
    const signalStart = signals.length
    activeRun = label
    const wallStart = performance.now()
    currentOperation = `${label} session refresh`
    await evaluate(client, `(() => {
      const ctx = globalThis.__DSH_SMOKE_CONTEXT__
      const sessions = ctx?.get?.('sessions') ?? ctx?.root?.get?.('sessions') ?? ctx?.sessions
      if (typeof sessions?.open !== 'function') throw new Error(JSON.stringify({
        ctxKeys: Object.keys(ctx ?? {}).slice(0, 30),
        getType: typeof ctx?.get,
        sessionType: typeof sessions,
        sessionKeys: Object.keys(sessions ?? {}).slice(0, 30),
      }))
      const startedAt = performance.now()
      const state = globalThis.__DSH_LIVE_REFRESH__ = { status: 'pending', startedAt }
      Promise.resolve(sessions.refresh()).then(() => {
        state.status = 'fulfilled'
        state.endedAt = performance.now()
      }, reason => {
        state.status = 'rejected'
        state.endedAt = performance.now()
        state.error = reason instanceof Error ? reason.message : String(reason)
      })
      return true
    })()`)
    await waitFor(client,
      `globalThis.__DSH_LIVE_REFRESH__?.status !== 'pending'`,
      `${label} session refresh`,
      60_000,
    )
    const refresh = await evaluate(client, `(() => {
      const state = globalThis.__DSH_LIVE_REFRESH__
      delete globalThis.__DSH_LIVE_REFRESH__
      if (state?.status === 'rejected') throw new Error(state.error)
      if (state?.status !== 'fulfilled') throw new Error('Session refresh state was lost')
      return {
        startedAt: state.startedAt,
        endedAt: state.endedAt,
        durationMs: state.endedAt - state.startedAt,
      }
    })()`)
    process.stderr.write(`[live-tavern] ${label} refresh ${refresh.durationMs.toFixed(1)}ms\n`)
    currentOperation = `${label} session open`
    const opened = await evaluate(client, `(() => {
      const ctx = globalThis.__DSH_SMOKE_CONTEXT__
      const sessions = ctx?.get?.('sessions') ?? ctx?.root?.get?.('sessions') ?? ctx?.sessions
      const startedAt = performance.now()
      sessions.open(${JSON.stringify(sessionId)})
      const endedAt = performance.now()
      return { startedAt, endedAt, durationMs: endedAt - startedAt }
    })()`)
    process.stderr.write(`[live-tavern] ${label} open ${opened.durationMs.toFixed(1)}ms\n`)
    const selector = `[data-agent-rp-tavern-total="${expectedScripts}"]`
    currentOperation = `${label} runtime mount`
    await waitFor(client, `document.querySelector(${JSON.stringify(selector)}) !== null`, `${label} Tavern runtime`, 60_000)
    const mounted = await evaluate(client, `performance.now() - ${JSON.stringify(opened.endedAt)}`)
    currentOperation = `${label} runtime settle`
    await waitFor(client, `(() => {
      const root = document.querySelector(${JSON.stringify(selector)})
      if (root === null) return false
      const ready = Number(root.getAttribute('data-agent-rp-tavern-ready'))
      const failed = Number(root.getAttribute('data-agent-rp-tavern-failed'))
      const permissions = Number(root.getAttribute('data-agent-rp-tavern-startup-permissions'))
      return ready + failed === ${expectedScripts}
        && (${JSON.stringify(allowPendingPermissions)} || permissions === 0)
    })()`, `${label} Tavern runtime settling`, 60_000)
    const settled = await evaluate(client, `performance.now() - ${JSON.stringify(opened.endedAt)}`)
    const observationStartedAt = performance.now()
    await delay(observationWindowMs)
    const observationMs = performance.now() - observationStartedAt
    const wallMs = performance.now() - wallStart - observationMs
    const state = await evaluate(client, `(() => {
      const root = document.querySelector(${JSON.stringify(selector)})
      const frames = [...root.querySelectorAll('[data-agent-rp-tavern-script]')]
      const open = document.querySelector('[data-agent-rp-action="open-tavern-panel"]')
      open?.click()
      return {
        dataset: { ...root.dataset },
        phases: frames.map(frame => ({
          id: frame.getAttribute('data-agent-rp-tavern-script'),
          phase: frame.getAttribute('data-agent-rp-tavern-phase'),
          scope: frame.getAttribute('data-agent-rp-tavern-script-scope'),
          title: frame.title,
        })),
        panelButton: open !== null,
        performance: {
          refresh: ${JSON.stringify(refresh)},
          open: ${JSON.stringify(opened)},
          mountedMs: ${JSON.stringify(mounted)},
          settledMs: ${JSON.stringify(settled)},
          observationMs: ${JSON.stringify(observationMs)},
          longTasks: (globalThis.__DSH_LIVE_TAVERN_PERF__?.longTasks ?? [])
            .filter(entry => entry.startTime >= ${JSON.stringify(opened.startedAt)}),
        },
        runtimeMessages: globalThis.__DSH_LIVE_TAVERN_PERF__?.tavernMessages ?? [],
        compatibility: globalThis.__dshAgentRpCompatibilitySnapshot?.(),
      }
    })()`)
    await waitFor(client,
      `document.querySelector('[data-agent-rp-surface="tavern-panel"]')?.getAttribute('aria-hidden') === 'false'`,
      `${label} Tavern panel opening`)
    const panel = await evaluate(client, `(() => {
      const root = document.querySelector('[data-agent-rp-surface="tavern-panel"]')
      const frames = [...root.querySelectorAll('iframe[data-agent-rp-tavern-script]')]
      const visible = frames.find(frame => getComputedStyle(frame).display !== 'none')
      const value = {
        open: root?.getAttribute('aria-hidden') === 'false',
        frameCount: frames.length,
        visibleTitle: visible?.title,
        visibleBody: visible?.contentDocument?.body?.innerText?.slice(0, 200),
      }
      root?.querySelector('[data-agent-rp-action="close-tavern-panel"]')?.click()
      return value
    })()`)
    currentOperation = `${label} complete`
    activeRun = undefined
    const runSignals = signals.slice(signalStart)
    const failureDetails = JSON.stringify({
      phases: state.phases,
      runtimeMessages: state.runtimeMessages,
      compatibility: state.compatibility,
      signals: runSignals,
    })
    assert.equal(Number(state.dataset.agentRpTavernTotal), expectedScripts)
    assert.equal(Number(state.dataset.agentRpTavernFailed), 0, failureDetails)
    assert.equal(Number(state.dataset.agentRpTavernReady), expectedScripts, failureDetails)
    if (!allowPendingPermissions) assert.equal(Number(state.dataset.agentRpTavernStartupPermissions), 0)
    assert.ok(state.phases.every(frame => frame.phase === 'ready'))
    assert.equal(state.panelButton, true)
    assert.equal(panel.open, true)
    assert.ok(panel.frameCount > 0)
    assert.deepEqual(state.compatibility?.issues ?? [], [])
    const unexpectedSignals = runSignals.filter(signal => signal.kind !== 'external-request'
      && (!allowPendingPermissions || signal.kind !== 'log'
        || !/Refused to connect|Fetch API cannot load/u.test(signal.text ?? '')))
    assert.deepEqual(unexpectedSignals, [])
    assert.deepEqual(runSignals.filter(signal => signal.kind === 'external-request'), [])
    return { label, sessionId, wallMs, ...state, panel, signals: runSignals }
  }

  const runs = []
  for (const [index, sessionId] of sessionIds.entries()) {
    runs.push(await measure(sessionId, index === 0 ? 'cold-runtime' : 'warm-runtime'))
  }
  const planProfiles = []
  for (const script of preflight.entries) {
    const value = await requestJson('/api/agent-rp/tavern-execution', {
      method: 'POST',
      json: {
        format: 0,
        characterId,
        ...(presetId === undefined ? {} : { presetId }),
        scope: script.scope,
        scriptId: script.scriptId,
        approvedOrigins: [],
      },
    })
    const execution = value.execution
    planProfiles.push({
      scope: script.scope,
      scriptId: script.scriptId,
      scriptName: script.scriptName,
      mode: execution.mode,
      sourceBytes: Buffer.byteLength(execution.source),
      inlineDependencyBytes: (execution.inlineDependencies ?? [])
        .reduce((total, source) => total + Buffer.byteLength(source), 0),
      moduleCount: execution.moduleDependencies?.length ?? 0,
      moduleBytes: (execution.moduleDependencies ?? [])
        .reduce((total, module) => total + Buffer.byteLength(module.source), 0),
      preloads: execution.preloads,
    })
  }
  const clientBundleBytes = await evaluate(client, `performance.getEntriesByType('resource')
    .find(entry => entry.name.includes('/plugins/@dsh-external/dsh-agent-rp/client.js'))?.encodedBodySize`)
  const report = {
    format: 0,
    card: cardPath === undefined ? 'synthetic' : basename(cardPath),
    ...(presetPath === undefined ? {} : { preset: basename(presetPath), presetId }),
    scriptIndex,
    skipEntryInitializer,
    expectedScripts,
    clientBundleBytes,
    planProfiles,
    runs,
  }
  const output = summaryOnly ? {
    format: report.format,
    card: report.card,
    ...(report.preset === undefined ? {} : { preset: report.preset }),
    scriptIndex: report.scriptIndex,
    expectedScripts: report.expectedScripts,
    clientBundleBytes: report.clientBundleBytes,
    planProfiles: report.planProfiles,
    runs: report.runs.map(run => ({
      label: run.label,
      wallMs: run.wallMs,
      refreshMs: run.performance.refresh.durationMs,
      openMs: run.performance.open.durationMs,
      mountedMs: run.performance.mountedMs,
      settledMs: run.performance.settledMs,
      observationMs: run.performance.observationMs,
      longTasks: run.performance.longTasks.length,
      ready: Number(run.dataset.agentRpTavernReady),
      failed: Number(run.dataset.agentRpTavernFailed),
      pendingPermissions: Number(run.dataset.agentRpTavernStartupPermissions),
      issues: run.compatibility?.issues ?? [],
      signals: run.signals,
    })),
  } : report
  process.stdout.write(`${JSON.stringify(output, null, 2)}\n`)
} finally {
  activeRun = undefined
  client.close()
}
