import assert from 'node:assert/strict'

function argument(name) {
  const index = process.argv.indexOf(name)
  const value = index < 0 ? undefined : process.argv[index + 1]
  if (value === undefined || value.startsWith('--')) throw new Error(`Missing ${name}`)
  return value
}

const origin = new URL(argument('--origin'))
if (origin.protocol !== 'http:' || origin.hostname !== '127.0.0.1' || origin.pathname !== '/') {
  throw new Error(`Recovery smoke origin must be an HTTP 127.0.0.1 root: ${origin.href}`)
}
const sessionId = argument('--session-id')
const characterId = argument('--character-id')
const presetId = argument('--preset-id')
const expectedGreeting = argument('--expected-greeting')
const stateSessionId = argument('--state-session-id')

async function requestJson(path, options = {}) {
  const response = await fetch(new URL(path, origin), {
    method: options.method ?? 'GET',
    headers: {
      accept: 'application/json',
      origin: origin.origin,
      ...(options.json === undefined ? {} : { 'content-type': 'application/json' }),
    },
    body: options.json === undefined ? undefined : JSON.stringify(options.json),
    redirect: 'error',
    signal: AbortSignal.timeout(10_000),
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
      rpcId: `bundled-agent-rp-recovery-${method}`,
      method,
      payload,
    },
  })
  if (envelope.result?.ok !== true) {
    throw new Error(`${method} failed: ${envelope.result?.error?.message ?? 'unknown RPC failure'}`)
  }
  return envelope.result.value
}

function eventOfType(events, type) {
  const event = events.find(candidate => candidate.type === type)
  assert.ok(event, `Recovered Session history is missing ${type}`)
  return event
}

function messageTexts(events, type) {
  return events.filter(event => event.type === type)
    .flatMap(event => event.data?.message?.content ?? event.data?.content ?? [])
    .filter(block => block.type === 'text')
    .map(block => block.text)
}

const characters = await requestJson('/api/agent-rp/characters')
assert.ok(characters.entries?.some(entry => entry.id === characterId), 'Recovered character library lost the imported card')
const presets = await requestJson('/api/agent-rp/presets')
assert.ok(presets.entries?.some(entry => entry.id === presetId), 'Recovered preset library lost the imported preset')
const history = await rpc('session.history', { sessionId })
assert.ok(Array.isArray(history.events), 'Recovered session.history returned no events')
const events = history.events.map(item => item.event)
const characterSeed = eventOfType(events, 'agent-rp/character-card-seed')
assert.equal(characterSeed.data?.source?.characterLibraryId, characterId)
assert.equal(characterSeed.data?.meta?.result?.selectedGreeting, expectedGreeting)
assert.equal(characterSeed.data?.meta?.raw?.data?.character_book?.entries?.length, 1)
assert.equal(eventOfType(events, 'agent-rp/sillytavern-preset-seed').data?.libraryId, presetId)
assert.ok(messageTexts(events, 'assistant/message').includes(expectedGreeting))
const stateHistory = await rpc('session.history', { sessionId: stateSessionId })
assert.ok(Array.isArray(stateHistory.events), 'Recovered state session.history returned no events')
const stateEvents = stateHistory.events.map(item => item.event)
const stateRun = stateEvents.find(event => event.type === 'command/run' && event.data?.name === 'rp-state')
assert.equal(stateRun?.type, 'command/run')
const stateDone = stateEvents.find(event => event.type === 'command/done'
  && event.data?.commandId === stateRun?.data?.commandId)
assert.equal(stateDone?.type, 'command/done')
assert.equal(stateDone?.data?.kind, 'success')
assert.equal(stateDone?.data?.text, undefined)
const stateEvent = stateEvents.find(event => event.type === 'agent-rp/state'
  && event.data?.sourceEventSeq === stateRun.seq)
assert.equal(stateEvent?.type, 'agent-rp/state')
assert.equal(stateEvent?.ignorable, true)
assert.equal(stateDone?.data?.sourceEventSeq, stateEvent.seq)
const stateRecord = stateEvent.data
assert.equal(stateRecord.id, 'state:android-smoke')
assert.equal(stateRecord.revision, 1)
assert.deepEqual(stateRecord.value, { phase: 'prepared' })
assert.equal(stateRecord.sourceEventSeq, stateRun.seq)

process.stdout.write(`${JSON.stringify({
  format: 0,
  recovered: true,
  stateRecovered: true,
  stateSessionId,
  sessionId,
  characterId,
  presetId,
})}\n`)
