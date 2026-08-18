import assert from 'node:assert/strict'
import test from 'node:test'
import { apply, inject } from './index.js'

test('registers only stable Native Host facts with the rc.7 shell environment', () => {
  let contributor
  const manifest = {
    protocol: 'dsh.native-host',
    version: 1,
    host: {
      platform: 'android',
      packageName: 'com.example.private',
    },
    capabilities: [
      { id: 'window.info', version: 2 },
      { id: 'host.info', version: 1 },
    ],
  }
  apply({
    nativeHost: { manifest: () => manifest },
    shellEnv: { register: value => { contributor = value } },
  })

  assert.deepEqual(inject, ['nativeHost', 'shellEnv'])
  assert.deepEqual(contributor.resolve(), {
    DSH_NATIVE_HOST_CAPABILITIES: 'host.info@1,window.info@2',
    DSH_NATIVE_HOST_PLATFORM: 'android',
    DSH_NATIVE_HOST_PROTOCOL: 'dsh.native-host/1',
  })
  assert.equal(JSON.stringify(contributor.resolve()).includes('com.example.private'), false)
})
