# Optional voice relay

Run this Node.js 24.14+ process separately from Community. No runtime packages are required. It binds to 127.0.0.1:41742 by default. Without both server-side settings below, GET /v1/voice/status reports {"available":false} and all voice POSTs return 503. Status indicates local configuration only. It does not verify an account, reachability, balance or entitlement.

```sh
node --test test/*.test.mjs
node server.mjs
```

Use systemd LoadCredential=deepseek:/protected/path with a file containing only the dedicated service key or supply VOICE_DEEPSEEK_API_KEY from a secret manager. Set SOL_AUTH_ME_URL to the complete trusted HTTPS Sol authentication endpoint ending in /me. Do not use an app session token as a provider key. Never package either server setting in the client. No chat credentials are required. There is no client-chosen endpoint, credential, model or voice.

For each POST, the client uses Authorization with its own existing Bearer sol_sess_ session. The relay performs an independent GET /me against the configured URL. This follows SolAccountAuthManager.kt. A 2xx JSON response needs a nonempty top-level uid and, when present, ok=true. A rejected or unavailable session cannot reach the voice provider. Redirects are disallowed. No request headers are copied to the provider.

| Method and path | Input | Success |
| --- | --- | --- |
| GET /v1/voice/status | No credentials needed | JSON with available |
| POST /v1/voice/asr | audio/wav, PCM16 mono or stereo, at most 8 MiB and 120 seconds | JSON with text |
| POST /v1/voice/tts | application/json containing only text, at most 64 KiB and 10,000 units | audio/wav, PCM16 |

The relay calls `https://api.deepseek.com/v1/tools/asr` with one multipart `file`. It sends `text`, `voice_id`, `format=wav` and `filter_markdown=true` to `https://api.deepseek.com/v1/tools/tts`. The relay handles transcription and readout. The selected chat model generates replies separately. See the provider's [ASR guide](https://api-docs.deepseek.com/guides/asr/) and [TTS guide](https://api-docs.deepseek.com/guides/tts/). The relay checks WAV headers and removes ancillary metadata. Han characters count as two units, other code points as one. The provider's language, duration and billing rules remain authoritative.

| Environment variable | Default |
| --- | --- |
| VOICE_PORT | 41742 |
| VOICE_STATE_DIR | ~/.codex-go-voice |
| VOICE_DEEPSEEK_SPEAKER | stella (or tide) |
| VOICE_TIMEOUT_MS | 60000 |
| VOICE_MAX_OUTPUT_BYTES | 16777216 |
| VOICE_AUTH_RPM | 240 |
| VOICE_USER_RPM / VOICE_GLOBAL_RPM | 12 / 120 |
| VOICE_USER_CONCURRENCY / VOICE_CONCURRENCY | 2 / 8 |
| VOICE_USER_ASR_SECONDS / VOICE_GLOBAL_ASR_SECONDS | 3600 / 72000 per UTC day |
| VOICE_USER_TTS_UNITS / VOICE_GLOBAL_TTS_UNITS | 24000 / 500000 per UTC day |

Run one process under a dedicated OS account with a persistent private state directory. SQLite stores only usage counters, pseudonymous account identifiers and their local HMAC salt. RPM windows are UTC minutes. Quotas count attempted provider work, including failed calls, to bound retry costs. No request bodies, keys, tokens, raw UIDs or transcripts are written by the application. Keep access logging, tracing of bodies and disk buffering disabled at ingress. Apply ingress connection and per-IP limits. Do not expose the Node port. Disclose provider processing and get appropriate consent before sending any voice data.

The following is a location snippet for a future reviewed HTTPS ingress change inside the application's existing server block. It does not modify DNS or start a public listener.

```nginx
location ^~ /sol-world/v1/voice/ {
    access_log off;
    client_max_body_size 8m;
    proxy_http_version 1.1;
    proxy_set_header Authorization $http_authorization;
    proxy_set_header Cookie "";
    proxy_request_buffering off;
    proxy_buffering off;
    proxy_read_timeout 75s;
    proxy_pass http://127.0.0.1:41742/v1/voice/;
}
```

Errors use a short JSON error code. Handle 401 by requesting sign-in, 400/413/415/422 as invalid input, 429 via Retry-After and 502/503/504 as provider or service unavailability. No automatic retries are made. The test suite injects local fake upstream responses and silent fixture bytes. It does not contact a provider or validate voice quality.
