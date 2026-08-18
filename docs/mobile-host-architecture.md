# Mobile Host architecture

The Android application is a general DSH Mobile Host. Agent RP is the first bundled product plugin, not the owner of the Android runtime.

```text
Android Mobile Host
  lifecycle · secure storage · notifications · future device capabilities
                         ↕
              versioned native-host protocol
                         ↕
DSH Core
  ├─ Agent RP Core
  └─ Tavern Compatibility (optional)
```

## Ownership

The Mobile Host owns Android lifecycle, PRoot, the supervised DSH process, WebView navigation policy and future Android permission prompts. DSH Core owns agent execution, sessions and capability consumers. Agent RP and Tavern Compatibility may consume DSH capabilities, but they do not import Android implementations or communicate with WebView bridges directly.

## Discovery transport

For each supervised DSH process, the app binds an ephemeral HTTP listener to `127.0.0.1`. The base URL is passed to that process as `DSH_NATIVE_HOST_ENDPOINT`. `GET /v1/capabilities` returns a versioned, read-only manifest described by [`protocol/native-host-v1.schema.json`](../protocol/native-host-v1.schema.json). The endpoint is replaced on restart and closed when the supervised process stops.

The discovery endpoint does not emit CORS headers and the app does not install `addJavascriptInterface`. A character-card script therefore receives no direct Android object. The intended consumer is a DSH native-host provider running in the supervised process.

## Security progression

Protocol version 1 exposes only non-sensitive host metadata. It deliberately has no bearer token: a token inherited through the DSH process environment would also be inherited by ordinary tool subprocesses and would not provide a trustworthy permission boundary.

Privileged capabilities remain unavailable until the protocol has all of the following:

- a DSH provider that removes bootstrap material before spawning tools;
- explicit capability identifiers and validated request fields;
- Android-owned consent and revocation state;
- request ids, deadlines, cancellation and bounded responses;
- an audit event for every privileged request and result;
- automated denial tests for pages, cards and unapproved subprocesses.

## Product compatibility

Agent RP Core stays usable without Tavern Compatibility. Tavern Compatibility translates supported legacy card behavior into DSH capabilities and cannot add Android privileges. Unsupported legacy behavior must fail visibly at that adapter instead of creating another path into the Mobile Host.

## Next vertical slices

1. Add a DSH native-host Service Definition, Android provider client and a keyless host-manifest snapshot.
2. Add read-only lifecycle status over the protocol with request deadlines and cancellation.
3. Design one privileged capability, such as the Android document picker, together with consent, audit and denial paths.
4. Move Agent RP packaging behind a product bundle selection so the Mobile Host can run DSH without Tavern Compatibility.
