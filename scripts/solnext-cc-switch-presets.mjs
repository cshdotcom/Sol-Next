#!/usr/bin/env node
// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Node 24+, tar. Offline. Run with --check to verify committed mobile assets.
// Source: https://github.com/farion1231/cc-switch/tree/v4.0.55 (MIT).
// Only the pinned preset modules are executed. No user configuration is read.
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { readFileSync, writeFileSync, mkdirSync, mkdtempSync, rmSync } from 'node:fs'
import { stripTypeScriptTypes } from 'node:module'
import { tmpdir } from 'node:os'
import { resolve, join } from 'node:path'
import { pathToFileURL } from 'node:url'
import assert from 'node:assert/strict'

const root = resolve(import.meta.dirname, '..')
const version = '4.0.55'
const revision = '82082b4c32a037206b04cfa071ebbde67ec785dd'
const sha = 'a8c84016e8268c487e22aeea311e52d6ad7aaa273c80a81e5420bf3c64a5beed'
const archive = join(root, 'codex-mobile/upstream/cc-switch-' + version + '.tar.gz')
const output = join(root, 'app/src/codexMobile/assets/solnext-models')
const files = [
  'copilotConfig', 'piThinkingProfiles', 'piModelCatalog', 'workbuddyChatPresets',
  ...['pi', 'copilot', 'mcode', 'codex', 'grokBuild', 'claude', 'claudeDesktop', 'codebuddy',
      'gemini', 'hermes', 'openclaw', 'opencode', 'zcode'].map(id => id + 'ProviderPresets'),
].map(id => 'src/config/' + id + '.ts').concat([
  'src/utils/grokBuildConfig.ts', 'src/utils/codexConfigUtils.ts', 'src/utils/textNormalization.ts',
])

async function upstream(dir) {
  assert.equal(createHash('sha256').update(readFileSync(archive)).digest('hex'), sha, 'unexpected CC Switch snapshot')
  const check = 'src-tauri/src/services/stream_check.rs'
  execFileSync('tar', ['-xzf', archive, '--strip-components', '1', '-C', dir,
    ...['LICENSE', 'package.json', check, ...files].map(f => 'cc-switch-' + revision + '/' + f)])
  const read = file => readFileSync(join(dir, file), 'utf8')
  assert.equal(JSON.parse(read('package.json')).version, version)
  for (const file of files) {
    let src = read(file)
    // ProviderCategory is type-only. Node strips explicit type imports, unlike this one.
    src = src.replace('import { ProviderCategory } from "../types";', '')
      .replace('@/utils/textNormalization', '../utils/textNormalization')
    // No npm dependencies. Use the original line scanner in codexConfigUtils
    // for the generated TOML. Only the Grok default constant is imported.
    if (file.endsWith('/grokBuildConfig.ts')) src = src.match(/export const GROK_BUILD_DEFAULT_MODEL = "[^"]+";/)[0]
    src = src.replace('import { parse as parseToml } from "smol-toml";',
      'const parseToml = () => { throw new Error("use upstream line scanner") }')
    const js = stripTypeScriptTypes(src).replace(/(from\s+")(\.\.?\/[\w/]+)"/g, '$1$2.mjs"')
    writeFileSync(join(dir, file.replace(/\.ts$/, '.mjs')), js)
  }
  const modules = {}
  for (const file of files) {
    const js = join(dir, file.replace(/\.ts$/, '.mjs'))
    Object.assign(modules, await import(pathToFileURL(js)))
  }
  modules.anthropicBase = read(check).match(/Some\("(https:\/\/api\.anthropic\.com)"\)/)[1]
  return { modules, license: read('LICENSE') }
}

const protocols = new Map(Object.entries({
  openai: 'openai', 'openai-completions': 'openai', 'openai-compatible': 'openai',
  openai_chat: 'openai', chat_completions: 'openai', '@ai-sdk/openai-compatible': 'openai',
  'openai-responses': 'openai_responses', openai_responses: 'openai_responses',
  codex_responses: 'openai_responses', '@ai-sdk/openai': 'openai_responses',
  anthropic: 'anthropic', 'anthropic-messages': 'anthropic', anthropic_messages: 'anthropic',
  '@ai-sdk/anthropic': 'anthropic', gemini_native: 'gemini', 'google-generative-ai': 'gemini',
}))

function endpoint(raw, protocol) {
  if (!raw || !URL.canParse(raw) || /[{}<>$?#\\]|(?:your|replace)[-_]/i.test(raw)) return null
  const u = new URL(raw)
  const local = u.hostname === 'localhost' || u.hostname === '127.0.0.1'
  if (u.username || u.password || (!local && (u.protocol !== 'https:' || u.port ||
      !/^[a-z0-9.-]+\.[a-z]{2,}$/.test(u.hostname) || /(?:^|\.)example\./.test(u.hostname))) ||
      (local && u.protocol !== 'http:') || !/^[/A-Za-z0-9_.-]*$/.test(u.pathname)) return null
  let path = u.pathname.replace(/\/+$/, '').replace(/\/(?:chat\/completions|messages|responses)$/, '')
  if (protocol === 'gemini') {
    if (!/\/v\d+(?:beta|alpha)?$/.test(path)) path += '/v1beta'
  } else {
    // The Android gateway takes a versioned base URL, not a full API method URL.
    if (!path) path = '/v1'
    if (protocol === 'anthropic' && !path.endsWith('/v1')) path += '/v1'
    if (u.hostname === 'generativelanguage.googleapis.com') return null // uses native Gemini on Android
    // Reject endpoints for which SolEmbeddedAgentRuntime would append a spurious /v1.
    if (protocol.startsWith('openai') && !/\/v\d+(?:beta|alpha)?$|\/v[134]\/|\/api\/coding$/.test(path)) return null
  }
  return u.origin + path
}

function kind(p, baseUrl) {
  const host = new URL(baseUrl).hostname
  if (host === 'api.openai.com') return 'openai'
  if (host === 'api.anthropic.com') return 'anthropic'
  if (host === 'generativelanguage.googleapis.com') return 'gemini'
  if (host === 'api.deepseek.com') return 'deepseek'
  if (host === 'openrouter.ai') return 'openrouter'
  if (host.endsWith('.bigmodel.cn') || host === 'api.z.ai') return 'zhipu'
  if (host.endsWith('.siliconflow.cn')) return 'siliconflow'
  if (host.includes('dashscope.')) return 'qwen'
  if (host.endsWith('.volces.com')) return 'doubao'
  if (p.category === 'local') return ({ Ollama: 'ollama', 'LM Studio': 'lmstudio', 'llama.cpp': 'llamacpp' })[p.name] || 'local'
  return 'custom'
}

function collect(m) {
  const rows = new Map()
  function add(p, url, api, models) {
    const protocol = protocols.get(api)
    if (!protocol || p.hidden || p.providerType || p.requiresOAuth || p.isCustomTemplate) return
    const baseUrl = endpoint(url, protocol)
    if (!baseUrl) return
    const name = p.name.trim()
    for (const raw of models) {
      const model = raw?.trim().replace(/\[1m\]$/i, '')
      if (!model || !/^[\w][\w.+:/-]*$/.test(model) ||
          /^(?:auto|default|model|custom|placeholder|example|your[-_].*)$/i.test(model)) continue
      // Match SolProviderGateway.isAllowedDeepSeekModel without silently changing the selected id.
      if ((/deepseek/i.test(model) || new URL(baseUrl).hostname === 'api.deepseek.com') &&
          !/^(?:deepseek-flash|deepseek-v4\.1-flash|deepseek-v41-flash|deepseek-v4\.1flash|deepseek-v4-1-flash)$/i.test(model.split('/').at(-1))) continue
      const key = [baseUrl, protocol, model].join(' ')
      if (!rows.has(key)) rows.set(key, { name, kind: kind(p, baseUrl), baseUrl, protocol, model })
    }
  }
  for (const p of [...m.codexProviderPresets, ...m.grokBuildProviderPresets]) {
    const api = p.apiFormat || m.codexApiFormatFromWireApi(m.extractCodexWireApi(p.config))
    add(p, m.extractCodexBaseUrl(p.config), api,
      [m.extractCodexModelName(p.config), ...(p.modelCatalog || []).map(x => x.model)])
  }
  for (const p of m.copilotProviderPresets) {
    const { provider, models } = p.settingsConfig
    add(p, provider.baseUrl, m.copilotApiFormatOf(provider), models.map(x => x.id))
  }
  for (const p of [...m.piProviderPresets, ...m.workbuddyChatPresets, ...m.openclawProviderPresets,
      ...m.mcodeOnlyPiPresets, ...m.hermesProviderPresets]) {
    const s = p.settingsConfig
    add(p, s.baseUrl || s.base_url, s.api || s.api_mode, (s.models || []).map(x => x.id))
  }
  for (const p of [...m.opencodeProviderPresets, ...m.zcodeProviderPresets]) {
    const s = p.settingsConfig
    add(p, s.options?.baseURL, s.npm || s.kind, Object.keys(s.models || {}))
  }
  for (const p of m.codebuddyProviderPresets) {
    const { url } = p.settingsConfig
    if (url?.endsWith('/chat/completions')) add(p, url, 'openai', [p.providerKey])
  }
  for (const p of m.providerPresets) {
    const env = p.settingsConfig?.env || {}
    add(p, env.ANTHROPIC_BASE_URL, p.apiFormat || 'anthropic', [
      env.ANTHROPIC_MODEL, env.ANTHROPIC_DEFAULT_OPUS_MODEL, env.ANTHROPIC_DEFAULT_SONNET_MODEL,
      env.ANTHROPIC_DEFAULT_HAIKU_MODEL, env.ANTHROPIC_SMALL_FAST_MODEL, env.CLAUDE_CODE_SUBAGENT_MODEL,
    ])
  }
  for (const p of m.claudeDesktopProviderPresets) {
    add(p, p.baseUrl, p.apiFormat, (p.modelRoutes || []).map(x => x.upstreamModel))
  }
  for (const p of m.geminiProviderPresets) {
    const env = p.settingsConfig?.env || {}
    add(p, p.baseURL || env.GOOGLE_GEMINI_BASE_URL, 'gemini_native', [p.model, env.GEMINI_MODEL, ...(p.agyModels || [])])
  }
  // The official Claude card delegates endpoint selection to the client. Use
  // CC Switch's own Anthropic SDK default and only role IDs also found as real
  // Messages model IDs, never desktop-only aliases or OAuth settings.
  const official = m.providerPresets.find(p => p.isOfficial && p.name === 'Claude Official')
  const ids = new Set([...rows.values()].filter(p => p.protocol === 'anthropic').map(p => p.model))
  add(official, m.anthropicBase, 'anthropic', Object.values(m.CLAUDE_DESKTOP_ROLE_ROUTE_IDS).filter(id => ids.has(id)))

  // Alphabetic order ignores upstream commercial placement and is locale-independent.
  return [...rows.values()].sort((a, b) => {
    const key = p => [p.name.toLowerCase(), p.baseUrl, p.protocol, p.model].join(' ')
    return key(a) < key(b) ? -1 : key(a) > key(b) ? 1 : 0
  })
}

// Verify the adapter against the real, pinned upstream parser and known routes.
function check(m, rows) {
  const sample = m.generateThirdPartyConfig('Sample', 'https://api.openai.com/v1', 'gpt-6.1-sol')
  assert.equal(m.extractCodexBaseUrl(sample), 'https://api.openai.com/v1')
  assert.equal(m.extractCodexModelName(sample), 'gpt-6.1-sol')
  assert.equal(m.codexApiFormatFromWireApi(m.extractCodexWireApi(sample)), 'openai_responses')
  assert.equal(m.codexApiFormatFromWireApi('chat'), 'openai_chat')
  assert.equal(m.codexApiFormatFromWireApi('anthropic'), 'anthropic')
  for (const bad of ['https://user:password@bad.invalid', 'https://YOUR_RESOURCE_NAME.azure.com',
    'https://api.example.com', 'https://site.tld?ref=partner', 'https://10.0.0.1', 'http://plain.tld']) {
    assert.equal(endpoint(bad, 'openai'), null)
  }
  assert(rows.length > 1000)
  for (const row of rows) {
    assert.deepEqual(Object.keys(row), ['name', 'kind', 'baseUrl', 'protocol', 'model'])
    assert.equal(endpoint(row.baseUrl, row.protocol), row.baseUrl)
    assert(!/[\p{Cc}{}<>]|https?:|(?:sk|key)-[a-z0-9]{16,}/iu.test(row.name + ' ' + row.model))
  }
  for (const [host, api, model] of [
    ['api.deepseek.com', 'openai', 'deepseek-flash'], ['api.openai.com', 'openai_responses'],
    ['api.anthropic.com', 'anthropic'], ['generativelanguage.googleapis.com', 'gemini'],
    ['openrouter.ai', 'openai'], ['api.moonshot.cn', 'openai'], ['localhost', 'openai'],
  ]) assert(rows.some(p => new URL(p.baseUrl).hostname === host && p.protocol === api && (!model || model === p.model)), host)
}

assert(process.argv.length === 2 || process.argv.length === 3 && process.argv[2] === '--check',
  'Usage: node scripts/solnext-cc-switch-presets.mjs [--check]')
const verify = process.argv[2] === '--check'
const dir = mkdtempSync(join(tmpdir(), 'solnext-presets-'))
try {
  const { modules, license } = await upstream(dir)
  assert(license.startsWith('MIT License\n\nCopyright (c) 2025 Jason Young'))
  const rows = collect(modules)
  check(modules, rows)
  const json = '[\n' + rows.map(p => '  ' + JSON.stringify(p)).join(',\n') + '\n]\n'
  if (!verify) mkdirSync(output, { recursive: true })
  for (const [file, text] of [['cc-switch-presets.json', json], ['cc-switch-LICENSE.txt', license]]) {
    const path = join(output, file)
    if (verify) assert(readFileSync(path, 'utf8') === text, 'stale mobile asset: ' + file)
    else writeFileSync(path, text)
  }
  const counts = Object.fromEntries(Object.entries(Object.groupBy(rows, row => row.protocol))
    .map(([k, items]) => [k, items.length]))
  console.log('CC Switch', version, verify ? 'verified' : 'generated', rows.length, 'presets,',
    new Set(rows.map(r => r.name)).size, 'names,', new Set(rows.map(r => new URL(r.baseUrl).hostname)).size,
    'hosts', counts)
} finally {
  rmSync(dir, { recursive: true, force: true })
}
