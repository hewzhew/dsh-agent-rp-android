import assert from 'node:assert/strict'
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
  throw new Error(`Smoke origin must be an HTTP 127.0.0.1 root: ${origin.href}`)
}
const workspacePath = resolve(argument('--workspace'))
await mkdir(workspacePath, { recursive: true })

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
      rpcId: `bundled-agent-rp-${method}`,
      method,
      payload,
    },
  })
  if (envelope.result?.ok !== true) {
    throw new Error(`${method} failed: ${envelope.result?.error?.message ?? 'unknown RPC failure'}`)
  }
  return envelope.result.value
}

async function sessionHistory(sessionId) {
  const value = await rpc('session.history', { sessionId })
  assert.ok(Array.isArray(value.events), 'session.history returned no events')
  return value.events.map(item => item.event)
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

const selectedGreeting = 'The reusable character resource is ready.'
const worldInfoContent = 'The lighthouse clock stops at midnight.'
const card = {
  spec: 'chara_card_v2',
  spec_version: '2.0',
  data: {
    name: 'Android assembly smoke',
    description: 'Synthetic SillyTavern card used only inside an isolated smoke profile.',
    personality: 'Deterministic.',
    scenario: 'Bundled runtime verification.',
    first_mes: 'Agent RP is running independently.',
    mes_example: '',
    creator_notes: '',
    system_prompt: '',
    post_history_instructions: '',
    alternate_greetings: [selectedGreeting],
    tags: ['smoke'],
    creator: 'dsh-android',
    character_version: '1.0',
    extensions: {},
    character_book: {
      name: 'Assembly world info',
      entries: [{
        id: 7,
        name: 'Lighthouse clock',
        keys: ['lighthouse'],
        secondary_keys: ['midnight'],
        content: worldInfoContent,
        enabled: true,
        insertion_order: 10,
        selective: false,
        constant: false,
        case_sensitive: false,
        match_whole_words: false,
        position: 'after_char',
        extensions: {},
      }],
    },
  },
}

const imported = await requestJson('/api/agent-rp/characters/import?filename=android-assembly-smoke.json', {
  method: 'POST',
  json: card,
})
assert.equal(imported.format, 0)
assert.equal(imported.outcome, 'created')
assert.equal(imported.entry?.name, card.data.name)
assert.match(imported.entry?.id ?? '', /^card-[a-f0-9]{32}$/u)
assert.equal(imported.entry?.worldInfoCount, 1)
const characterId = imported.entry.id

const characterList = await requestJson('/api/agent-rp/characters')
assert.ok(characterList.entries.some(entry => entry.id === characterId), 'character library did not retain the card')
const worldInfo = await requestJson(`/api/agent-rp/characters/${characterId}/world-info?offset=0&limit=40`)
assert.equal(worldInfo.page?.total, 1)
assert.equal(worldInfo.page?.entries?.[0]?.content, worldInfoContent)

const presetName = 'Android assembly preset'
const preset = {
  prompts: [
    { identifier: 'main', name: 'Main', role: 'system', content: 'Keep the synthetic roleplay deterministic.' },
    { identifier: 'worldInfoBefore', name: 'World info', role: 'system', content: '', marker: true },
  ],
  prompt_order: [{
    character_id: 100001,
    order: [
      { identifier: 'main', enabled: true },
      { identifier: 'worldInfoBefore', enabled: true },
    ],
  }],
  temperature: 0.7,
}
const importedPreset = await requestJson(`/api/agent-rp/presets?filename=${encodeURIComponent(`${presetName}.json`)}`, {
  method: 'POST',
  json: preset,
})
assert.equal(importedPreset.format, 0)
assert.match(importedPreset.entry?.id ?? '', /^[a-z0-9-]{8,80}$/u)
const presetId = importedPreset.entry.id
const presetList = await requestJson('/api/agent-rp/presets')
const presetSummary = presetList.entries.find(entry => entry.id === presetId)
assert.equal(presetSummary?.name, presetName)
assert.equal(presetSummary?.promptCount, 2)
assert.equal(presetSummary?.enabledCount, 2)

const workspace = await rpc('workspace.create', { path: workspacePath })
assert.match(workspace.workspace?.workspaceId ?? '', /\S/u)
const sourceSession = await rpc('session.create', { workspaceId: workspace.workspace.workspaceId })
assert.match(sourceSession.sessionId ?? '', /\S/u)

const characterLaunch = await requestJson('/api/agent-rp/sessions', {
  method: 'POST',
  json: {
    format: 0,
    sourceSessionId: sourceSession.sessionId,
    kind: 'character',
    characterId,
    greetingIndex: 1,
    presetId,
  },
})
assert.equal(characterLaunch.format, 0)
assert.equal(characterLaunch.title, card.data.name)
assert.match(characterLaunch.sessionId ?? '', /\S/u)
const characterEvents = await sessionHistory(characterLaunch.sessionId)
const characterSeed = eventOfType(characterEvents, 'agent-rp/character-card-seed')
assert.equal(characterSeed.data?.source?.characterLibraryId, characterId)
assert.equal(characterSeed.data?.meta?.result?.selectedGreeting, selectedGreeting)
assert.equal(characterSeed.data?.meta?.raw?.data?.character_book?.entries?.[0]?.content, worldInfoContent)
const characterPresetSeed = eventOfType(characterEvents, 'agent-rp/sillytavern-preset-seed')
assert.equal(characterPresetSeed.data?.libraryId, presetId)
assert.equal(characterPresetSeed.data?.result?.name, presetName)
assert.ok(messageTexts(characterEvents, 'assistant/message').includes(selectedGreeting))

const stateRequest = {
  format: 0,
  operation: 'set',
  id: 'state:android-smoke',
  expectedRevision: 0,
  value: { phase: 'prepared' },
}
const stateCommand = await requestJson('/api/agent-rp/command', {
  method: 'POST',
  json: {
    format: 0,
    sessionId: characterLaunch.sessionId,
    line: `/rp-state ${JSON.stringify(stateRequest)}`,
  },
})
assert.equal(stateCommand.matched, true)
assert.match(stateCommand.commandId ?? '', /\S/u)
const stateEvents = await sessionHistory(characterLaunch.sessionId)
const stateRun = stateEvents.find(event => event.type === 'command/run'
  && event.data?.commandId === stateCommand.commandId)
assert.equal(stateRun?.type, 'command/run')
assert.equal(stateRun?.data?.name, 'rp-state')
const stateDone = stateEvents.find(event => event.type === 'command/done'
  && event.data?.commandId === stateCommand.commandId)
assert.equal(stateDone?.type, 'command/done')
assert.equal(stateDone?.data?.kind, 'success')
assert.equal(stateDone?.data?.text, undefined)
const stateEvent = stateEvents.find(event => event.type === 'agent-rp/state'
  && event.data?.sourceEventSeq === stateRun.seq)
assert.equal(stateEvent?.type, 'agent-rp/state')
assert.equal(stateEvent?.ignorable, true)
assert.equal(stateDone?.data?.sourceEventSeq, stateEvent.seq)
const stateRecord = stateEvent.data
assert.deepEqual(stateRecord.value, stateRequest.value)
assert.equal(stateRecord.id, stateRequest.id)
assert.equal(stateRecord.revision, 1)
assert.equal(stateRecord.sourceEventSeq, stateRun.seq)

const importedAssistant = 'Imported first turn.'
const importedUser = 'Imported reply.'
const chatJsonl = [
  {
    user_name: 'Android player',
    character_name: card.data.name,
    create_date: '2026-08-19T00:00:00.000Z',
    chat_metadata: { source: 'bundled-assembly-smoke' },
  },
  {
    name: card.data.name,
    mes: importedAssistant,
    is_user: false,
    is_system: false,
    send_date: '2026-08-19T00:00:01.000Z',
    swipes: [importedAssistant, 'Alternate imported turn.'],
    swipe_id: 0,
    extra: { model: 'fixture' },
  },
  {
    name: 'Android player',
    mes: importedUser,
    is_user: true,
    is_system: false,
    send_date: '2026-08-19T00:00:02.000Z',
    extra: {},
  },
].map(value => JSON.stringify(value)).join('\n') + '\n'
const importedChat = await requestJson('/api/agent-rp/sillytavern-chats?filename=android-history.jsonl', {
  method: 'POST',
  headers: { 'content-type': 'application/x-ndjson' },
  body: chatJsonl,
})
assert.equal(importedChat.format, 0)
assert.match(importedChat.upload?.id ?? '', /^chat-[a-f0-9]{32}$/u)
assert.equal(importedChat.upload?.messageCount, 2)
const chatId = importedChat.upload.id

const chatLaunch = await requestJson('/api/agent-rp/sessions', {
  method: 'POST',
  json: {
    format: 0,
    sourceSessionId: sourceSession.sessionId,
    kind: 'chat',
    importId: chatId,
    characterId,
    presetId,
  },
})
assert.equal(chatLaunch.format, 0)
assert.equal(chatLaunch.title, card.data.name)
assert.match(chatLaunch.sessionId ?? '', /\S/u)
const chatEvents = await sessionHistory(chatLaunch.sessionId)
assert.equal(eventOfType(chatEvents, 'agent-rp/character-card-seed').data?.source?.characterLibraryId, characterId)
assert.equal(eventOfType(chatEvents, 'agent-rp/sillytavern-preset-seed').data?.libraryId, presetId)
const chatImport = eventOfType(chatEvents, 'agent-rp/sillytavern-chat-import')
assert.equal(chatImport.data?.messages?.length, 2)
assert.ok(messageTexts(chatEvents, 'assistant/message').includes(importedAssistant))
assert.ok(messageTexts(chatEvents, 'user/message').includes(importedUser))

process.stdout.write(`${JSON.stringify({
  format: 0,
  characterId,
  worldInfoEntries: worldInfo.page.total,
  presetId,
  chatId,
  workspaceId: workspace.workspace.workspaceId,
  sourceSessionId: sourceSession.sessionId,
  selectedGreeting,
  stateCommand: true,
  stateSessionId: characterLaunch.sessionId,
  launchedSessions: [characterLaunch.sessionId, chatLaunch.sessionId],
})}\n`)
