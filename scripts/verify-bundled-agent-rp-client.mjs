import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { mkdir } from 'node:fs/promises'
import { resolve } from 'node:path'

function argument(name) {
  const index = process.argv.indexOf(name)
  const value = index < 0 ? undefined : process.argv[index + 1]
  if (value === undefined || value.startsWith('--')) throw new Error(`Missing ${name}`)
  return value
}

const origin = new URL(argument('--origin'))
if (origin.protocol !== 'http:' || origin.hostname !== '127.0.0.1' || origin.pathname !== '/') {
  throw new Error(`Client smoke origin must be an HTTP 127.0.0.1 root: ${origin.href}`)
}
const browserExecutable = resolve(argument('--browser'))
const browserProfile = resolve(argument('--profile'))
const sourceSessionId = argument('--source-session')
const characterId = argument('--character-id')
const presetId = argument('--preset-id')
const expectedGreeting = argument('--expected-greeting')
await mkdir(browserProfile, { recursive: true })
const runtimeSignals = []
const networkSignals = []

function delay(milliseconds) {
  return new Promise(resolveDelay => setTimeout(resolveDelay, milliseconds))
}

function timeoutAfter(milliseconds, message) {
  return new Promise((_, reject) => {
    const timer = setTimeout(() => reject(new Error(message)), milliseconds)
    timer.unref()
  })
}

async function waitForDevTools(child) {
  let output = ''
  return await Promise.race([
    new Promise((resolveUrl, reject) => {
      child.stderr.setEncoding('utf8')
      child.stderr.on('data', chunk => {
        output = `${output}${chunk}`.slice(-16_384)
        const match = /DevTools listening on (ws:\/\/\S+)/u.exec(output)
        if (match !== null) resolveUrl(match[1])
      })
      child.once('exit', code => reject(new Error(`Browser exited before DevTools was ready (${code}): ${output}`)))
    }),
    timeoutAfter(15_000, 'Browser DevTools endpoint did not become ready'),
  ])
}

class CdpConnection {
  #nextId = 1
  #pending = new Map()
  #listeners = new Set()
  #socket

  constructor(url) {
    this.#socket = new WebSocket(url)
  }

  async open() {
    if (this.#socket.readyState === WebSocket.OPEN) return
    await Promise.race([
      new Promise((resolveOpen, reject) => {
        this.#socket.addEventListener('open', resolveOpen, { once: true })
        this.#socket.addEventListener('error', () => reject(new Error('CDP WebSocket failed to open')), { once: true })
      }),
      timeoutAfter(5_000, 'CDP WebSocket open timed out'),
    ])
    this.#socket.addEventListener('message', event => {
      const message = JSON.parse(String(event.data))
      if (message.id !== undefined) {
        const pending = this.#pending.get(message.id)
        if (pending === undefined) return
        this.#pending.delete(message.id)
        if (message.error === undefined) pending.resolve(message.result)
        else pending.reject(new Error(`CDP ${pending.method} failed: ${message.error.message}`))
        return
      }
      for (const listener of this.#listeners) listener(message)
    })
  }

  send(method, params = {}, sessionId) {
    const id = this.#nextId++
    return new Promise((resolveResult, reject) => {
      this.#pending.set(id, { method, resolve: resolveResult, reject })
      this.#socket.send(JSON.stringify({ id, method, params, ...(sessionId === undefined ? {} : { sessionId }) }))
    })
  }

  waitFor(method, sessionId, milliseconds) {
    return Promise.race([
      new Promise(resolveEvent => {
        const listener = message => {
          if (message.method !== method || message.sessionId !== sessionId) return
          this.#listeners.delete(listener)
          resolveEvent(message.params)
        }
        this.#listeners.add(listener)
      }),
      timeoutAfter(milliseconds, `CDP event ${method} timed out`),
    ])
  }

  listen(listener) {
    this.#listeners.add(listener)
    return () => this.#listeners.delete(listener)
  }
}

async function evaluate(cdp, sessionId, expression) {
  const result = await cdp.send('Runtime.evaluate', {
    expression,
    awaitPromise: true,
    returnByValue: true,
  }, sessionId)
  if (result.exceptionDetails !== undefined) {
    throw new Error(result.exceptionDetails.exception?.description ?? result.exceptionDetails.text)
  }
  return result.result?.value
}

async function waitForExpression(cdp, sessionId, expression, label) {
  const deadline = Date.now() + 15_000
  while (Date.now() < deadline) {
    if (await evaluate(cdp, sessionId, expression) === true) return
    await delay(200)
  }
  const diagnostic = await evaluate(cdp, sessionId, `JSON.stringify({
    url: location.href,
    title: document.title,
    body: document.body?.innerText?.slice(0, 1000),
    buttons: [...document.querySelectorAll('button')].map(button => ({
      label: button.getAttribute('aria-label'), text: button.textContent?.trim(), title: button.title,
    })).slice(0, 80),
    scripts: [...document.scripts].map(script => script.src || script.type),
    bootEntries: globalThis.__DSH_BOOT__?.entries?.map(entry => ({
      id: entry.id, url: entry.url, immediately: entry.immediately,
    })),
    agentModule: globalThis.__DSH_MODULES__ === undefined ? undefined : {
      factory: globalThis.__DSH_MODULES__.factories?.has('@dsh-external/dsh-agent-rp'),
      loaded: globalThis.__DSH_MODULES__.loadCache?.has('@dsh-external/dsh-agent-rp'),
      pending: globalThis.__DSH_MODULES__.pendingArrival?.has('@dsh-external/dsh-agent-rp'),
    },
    agentStyle: document.querySelector('style[data-agent-rp-responsive]') !== null,
    agentEntry: (() => {
      const ctx = globalThis.__DSH_SMOKE_CONTEXT__
      const entry = ctx?.loader?.entries?.().find(candidate => candidate.options?.name === '@dsh-external/dsh-agent-rp')
      return entry === undefined ? undefined : {
        state: entry.fiber?.state,
        inject: Object.keys(entry.fiber?.inject ?? {}),
        missing: Object.keys(entry.fiber?.inject ?? {}).filter(key => ctx.get(key) === undefined),
      }
    })(),
  })`)
  throw new Error(`Published Web client did not render ${label}: ${diagnostic}; signals=${JSON.stringify(runtimeSignals)}; network=${JSON.stringify(networkSignals)}`)
}

async function rpc(method, payload) {
  const response = await fetch(new URL(`/api/${method}`, origin), {
    method: 'POST',
    headers: {
      accept: 'application/json',
      'content-type': 'application/json',
      origin: origin.origin,
    },
    body: JSON.stringify({
      type: 'client-request',
      rpcId: `bundled-agent-rp-client-${method}`,
      method,
      payload,
    }),
    signal: AbortSignal.timeout(10_000),
  })
  const envelope = await response.json()
  if (!response.ok || envelope.result?.ok !== true) {
    throw new Error(`${method} failed: ${envelope.result?.error?.message ?? response.status}`)
  }
  return envelope.result.value
}

function eventOfType(events, type) {
  const event = events.find(candidate => candidate.type === type)
  assert.ok(event, `Session history is missing ${type}`)
  return event
}

function messageTexts(events, type) {
  return events.filter(event => event.type === type)
    .flatMap(event => event.data?.message?.content ?? event.data?.content ?? [])
    .filter(block => block.type === 'text')
    .map(block => block.text)
}

const browser = spawn(browserExecutable, [
  '--headless=new',
  '--disable-gpu',
  '--no-first-run',
  '--no-default-browser-check',
  '--disable-background-networking',
  '--disable-component-update',
  '--disable-sync',
  '--remote-debugging-port=0',
  `--user-data-dir=${browserProfile}`,
  'about:blank',
], { stdio: ['ignore', 'ignore', 'pipe'], windowsHide: true })

let cdp
try {
  const devToolsUrl = await waitForDevTools(browser)
  cdp = new CdpConnection(devToolsUrl)
  await cdp.open()
  const target = await cdp.send('Target.createTarget', { url: 'about:blank' })
  const attached = await cdp.send('Target.attachToTarget', { targetId: target.targetId, flatten: true })
  const sessionId = attached.sessionId
  const errors = []
  cdp.listen(message => {
    if (message.sessionId !== sessionId) return
    if (message.method === 'Runtime.exceptionThrown') {
      const text = message.params?.exceptionDetails?.exception?.description ?? message.params?.exceptionDetails?.text
      errors.push(text)
      runtimeSignals.push(text)
    }
    if (message.method === 'Log.entryAdded' && message.params?.entry?.level === 'error') {
      const entry = message.params.entry
      const text = entry.url === undefined ? entry.text : `${entry.text} (${entry.url})`
      errors.push(text)
      runtimeSignals.push(text)
    }
    if (message.method === 'Runtime.consoleAPICalled'
      && (message.params?.type === 'error' || message.params?.type === 'warning')) {
      const text = (message.params.args ?? []).map(value => value.value ?? value.description).join(' ')
      runtimeSignals.push(`${message.params.type}: ${text}`)
    }
    if (message.method === 'Network.loadingFailed') {
      networkSignals.push(`failed: ${message.params?.errorText}`)
    }
    if (message.method === 'Network.responseReceived') {
      const response = message.params?.response
      if (response?.url?.includes('/plugins/@dsh-external/dsh-agent-rp/') || response?.status >= 400) {
        networkSignals.push(`${response.status} ${response.url}`)
      }
    }
  })
  await cdp.send('Runtime.enable', {}, sessionId)
  await cdp.send('Page.enable', {}, sessionId)
  await cdp.send('Log.enable', {}, sessionId)
  await cdp.send('Network.enable', {}, sessionId)
  await cdp.send('Page.addScriptToEvaluateOnNewDocument', { source: `
    Object.defineProperty(globalThis, '__DSH_MODULES__', {
      configurable: true,
      set(value) {
        Object.defineProperty(globalThis, '__DSH_MODULES__', {
          configurable: true, enumerable: true, value, writable: true,
        })
        const RegistryService = value?.seed?.get('@deepseek-ai/cordis')?.RegistryService
        const prototype = RegistryService?.prototype
        if (prototype === undefined || prototype.__dshSmokeWrapped === true
          || typeof prototype.plugin !== 'function') return
        const plugin = prototype.plugin
        Object.defineProperty(prototype, '__dshSmokeWrapped', { value: true })
        prototype.plugin = function (...args) {
          globalThis.__DSH_SMOKE_CONTEXT__ ??= this.ctx
          return plugin.apply(this, args)
        }
      },
    })
  ` }, sessionId)
  const loaded = cdp.waitFor('Page.loadEventFired', sessionId, 15_000)
  await cdp.send('Page.navigate', { url: origin.href }, sessionId)
  await loaded
  await waitForExpression(
    cdp,
    sessionId,
    `document.querySelector('[data-agent-rp-action="open-workbench"]') !== null
      || [...document.querySelectorAll('button')].some(button => button.textContent?.trim() === '继续')`,
    'the DSH Web shell',
  )
  await evaluate(cdp, sessionId, `(() => {
    const button = [...document.querySelectorAll('button')]
      .find(candidate => candidate.textContent?.trim() === '继续')
    button?.click()
    return button !== undefined
  })()`)
  await evaluate(cdp, sessionId, `(() => {
    if (document.querySelector('[data-agent-rp-action="open-workbench"]') !== null) return false
    const button = document.querySelector('button[aria-label="打开侧边栏"]')
    button?.click()
    return button !== null
  })()`)
  await waitForExpression(
    cdp,
    sessionId,
    "document.querySelector('[data-agent-rp-action=\"open-workbench\"]') !== null",
    'the Agent RP sidebar destination',
  )
  const sidebarSlot = await evaluate(cdp, sessionId, `document
    .querySelector('[data-agent-rp-action="open-workbench"]')
    ?.closest('[data-agent-rp-sidebar-slot]')
    ?.getAttribute('data-agent-rp-sidebar-slot')`)
  assert.equal(sidebarSlot, 'footer-action')
  assert.equal(await evaluate(
    cdp,
    sessionId,
    "document.querySelector('[data-agent-rp-action=\"open-workbench\"]')?.getAttribute('aria-label')",
  ), 'Agent RP')
  await evaluate(
    cdp,
    sessionId,
    "document.querySelector('[data-agent-rp-action=\"open-workbench\"]')?.click()",
  )
  await waitForExpression(
    cdp,
    sessionId,
    "document.querySelector('[data-agent-rp-workbench]') !== null",
    'the Agent RP workbench',
  )
  await waitForExpression(cdp, sessionId, `(() => {
    const trigger = document.querySelector('[data-agent-rp-action="open-workbench"]')
    const drawer = document.querySelector('[data-agent-rp-workbench]')
    if (!(trigger instanceof HTMLElement) || !(drawer instanceof HTMLElement)) return false
    let ancestor = trigger.parentElement
    while (ancestor !== null && ancestor !== document.body && ancestor !== document.documentElement) {
      const rectangle = ancestor.getBoundingClientRect()
      if (rectangle.left <= 2 && rectangle.height >= innerHeight * .75) {
        const widest = Math.max(0, innerWidth - 320)
        const expected = rectangle.right <= widest ? rectangle.right : Math.min(56, widest)
        return Math.abs(drawer.getBoundingClientRect().left - expected) <= 1
      }
      ancestor = ancestor.parentElement
    }
    return false
  })()`, 'the Agent RP workbench aligned with the legacy sidebar')
  const geometry = await evaluate(cdp, sessionId, `(() => {
    const trigger = document.querySelector('[data-agent-rp-action="open-workbench"]')
    const drawer = document.querySelector('[data-agent-rp-workbench]')
    if (!(trigger instanceof HTMLElement) || !(drawer instanceof HTMLElement)) return undefined
    let ancestor = trigger.parentElement
    while (ancestor !== null && ancestor !== document.body && ancestor !== document.documentElement) {
      const rectangle = ancestor.getBoundingClientRect()
      if (rectangle.left <= 2 && rectangle.height >= innerHeight * .75) {
        return {
          drawerLeft: drawer.getBoundingClientRect().left,
          sidebarRight: rectangle.right,
          viewportWidth: innerWidth,
        }
      }
      ancestor = ancestor.parentElement
    }
    return undefined
  })()`)
  assert.equal(typeof geometry?.drawerLeft, 'number')
  assert.equal(typeof geometry?.sidebarRight, 'number')
  assert.equal(typeof geometry?.viewportWidth, 'number')
  const widestLeftWithUsableContent = Math.max(0, geometry.viewportWidth - 320)
  const expectedDrawerLeft = geometry.sidebarRight <= widestLeftWithUsableContent
    ? geometry.sidebarRight
    : Math.min(56, widestLeftWithUsableContent)
  assert.ok(Math.abs(geometry.drawerLeft - expectedDrawerLeft) <= 1,
    `Agent RP drawer started at ${geometry.drawerLeft}, expected ${expectedDrawerLeft}`)

  await evaluate(cdp, sessionId, `document
    .querySelector('button[aria-label="关闭 Agent RP 工作台"]')?.click()`)
  await waitForExpression(
    cdp,
    sessionId,
    "document.querySelector('[data-agent-rp-workbench]') === null",
    'the Agent RP workbench closing before native New Session',
  )
  assert.equal(await evaluate(cdp, sessionId, `(() => {
    const button = [...document.querySelectorAll('button')]
      .find(candidate => candidate.getAttribute('aria-label') === '新建会话')
    button?.click()
    return button !== undefined
  })()`), true)
  await waitForExpression(cdp, sessionId, `(() => {
    const ctx = globalThis.__DSH_SMOKE_CONTEXT__
    const sessions = ctx?.get?.('sessions') ?? ctx?.sessions
    return sessions?.list?.getSnapshot?.().current === ${JSON.stringify(sourceSessionId)}
  })()`, 'the native New Session action selecting the retained blank Session')

  await evaluate(
    cdp,
    sessionId,
    "document.querySelector('[data-agent-rp-action=\"open-workbench\"]')?.click()",
  )
  await waitForExpression(
    cdp,
    sessionId,
    "document.querySelector('[data-agent-rp-workbench]') !== null",
    'the Agent RP workbench reopening for roleplay launch',
  )
  await waitForExpression(cdp, sessionId, `(() => {
    const access = document.querySelector('[data-agent-rp-workspace-access]')
    const toggle = document.querySelector('[data-agent-rp-action="toggle-workspace-access"]')
    return access?.getAttribute('data-agent-rp-workspace-enabled') === 'true'
      || (toggle instanceof HTMLButtonElement && !toggle.disabled)
  })()`, 'the Agent RP workspace access control')
  await evaluate(cdp, sessionId, `(() => {
    const access = document.querySelector('[data-agent-rp-workspace-access]')
    if (access?.getAttribute('data-agent-rp-workspace-enabled') === 'true') return false
    const toggle = document.querySelector('[data-agent-rp-action="toggle-workspace-access"]')
    if (toggle instanceof HTMLButtonElement && !toggle.disabled) toggle.click()
    return true
  })()`)
  await waitForExpression(
    cdp,
    sessionId,
    "document.querySelector('[data-agent-rp-workspace-access]')?.getAttribute('data-agent-rp-workspace-enabled') === 'true'",
    'Agent RP access enabled for the current Workspace',
  )
  await waitForExpression(cdp, sessionId, `(() => {
    const button = document.querySelector('[data-agent-rp-action="open-character-library"]')
    return button instanceof HTMLButtonElement && !button.disabled
      && button.getAttribute('data-agent-rp-source-session') === ${JSON.stringify(sourceSessionId)}
  })()`, 'the character chooser enabled for the blank Session')
  await evaluate(
    cdp,
    sessionId,
    "document.querySelector('[data-agent-rp-action=\"open-character-library\"]')?.click()",
  )
  await waitForExpression(cdp, sessionId, `document
    .querySelector('[data-agent-rp-character-launcher]')
    ?.getAttribute('data-agent-rp-selected-character-id') === ${JSON.stringify(characterId)}`,
  'the imported character selected in the launcher')
  assert.equal(await evaluate(cdp, sessionId, `(() => {
    const launcher = document.querySelector('[data-agent-rp-character-launcher]')
    const button = [...(launcher?.querySelectorAll('button') ?? [])]
      .find(candidate => candidate.textContent?.includes('备选开场 1'))
    button?.click()
    return button !== undefined
  })()`), true)
  await waitForExpression(cdp, sessionId, `(() => {
    const launcher = document.querySelector('[data-agent-rp-character-launcher]')
    return [...(launcher?.querySelectorAll('button') ?? [])]
      .some(candidate => candidate.textContent?.includes('备选开场 1')
        && candidate.getAttribute('aria-pressed') === 'true')
  })()`, 'the alternate greeting selected')
  assert.equal(await evaluate(cdp, sessionId, `(() => {
    const select = document.querySelector('select#agent-rp-session-preset')
    if (!(select instanceof HTMLSelectElement)) return false
    const setter = Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value')?.set
    setter?.call(select, ${JSON.stringify(presetId)})
    select.dispatchEvent(new Event('change', { bubbles: true }))
    return true
  })()`), true)
  await waitForExpression(cdp, sessionId, `document
    .querySelector('[data-agent-rp-character-launcher]')
    ?.getAttribute('data-agent-rp-selected-preset-id') === ${JSON.stringify(presetId)}`,
  'the imported preset selected for the roleplay launch')
  await waitForExpression(cdp, sessionId, `(() => {
    const button = document.querySelector('[data-agent-rp-start-readiness]')
    return button instanceof HTMLButtonElement && !button.disabled
      && button.getAttribute('data-agent-rp-start-action') === 'start'
  })()`, 'the roleplay launch action becoming ready')
  await evaluate(
    cdp,
    sessionId,
    "document.querySelector('[data-agent-rp-start-readiness]')?.click()",
  )
  await waitForExpression(cdp, sessionId, `(() => {
    const ctx = globalThis.__DSH_SMOKE_CONTEXT__
    const sessions = ctx?.get?.('sessions') ?? ctx?.sessions
    const current = sessions?.list?.getSnapshot?.().current
    return typeof current === 'string' && current !== ${JSON.stringify(sourceSessionId)}
      && document.querySelector('[data-agent-rp-character-launcher]') === null
  })()`, 'the UI-launched roleplay Session')
  const launchedSessionId = await evaluate(cdp, sessionId, `(() => {
    const ctx = globalThis.__DSH_SMOKE_CONTEXT__
    const sessions = ctx?.get?.('sessions') ?? ctx?.sessions
    return sessions?.list?.getSnapshot?.().current
  })()`)
  assert.equal(typeof launchedSessionId, 'string')
  await waitForExpression(
    cdp,
    sessionId,
    `document.body?.innerText?.includes(${JSON.stringify(expectedGreeting)}) === true`,
    'the selected greeting in the conversation UI',
  )
  const history = await rpc('session.history', { sessionId: launchedSessionId })
  assert.ok(Array.isArray(history.events), 'session.history returned no UI-launched events')
  const events = history.events.map(item => item.event)
  const characterSeed = eventOfType(events, 'agent-rp/character-card-seed')
  assert.equal(characterSeed.data?.source?.characterLibraryId, characterId)
  assert.equal(characterSeed.data?.meta?.result?.selectedGreeting, expectedGreeting)
  assert.equal(characterSeed.data?.meta?.raw?.data?.character_book?.entries?.length, 1)
  assert.equal(eventOfType(events, 'agent-rp/sillytavern-preset-seed').data?.libraryId, presetId)
  assert.ok(messageTexts(events, 'assistant/message').includes(expectedGreeting))
  if (errors.length > 0) {
    throw new Error(`Web client reported runtime errors: ${errors.join(' | ')}; network=${JSON.stringify(networkSignals)}`)
  }
  process.stdout.write(`${JSON.stringify({
    format: 0,
    destination: true,
    workbench: true,
    roleplayLaunch: true,
    sessionId: launchedSessionId,
    sidebarSlot,
    drawerLeft: geometry.drawerLeft,
  })}\n`)
} finally {
  if (cdp !== undefined) {
    try {
      await Promise.race([cdp.send('Browser.close'), delay(2_000)])
    } catch {
      // The browser may close the CDP socket before acknowledging Browser.close.
    }
  }
  if (browser.exitCode === null) browser.kill()
}
