#!/usr/bin/env node
// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Node 24+, tar. Offline. Run with --check to verify committed mobile assets.
// Current provider/model catalog: vendored CC Switch v4.0.63 (MIT).
// The v4.0.55 snapshot remains as a compatibility catalog for existing choices.
// Only pinned upstream preset modules are executed. No user configuration is read.
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { readFileSync, writeFileSync, mkdirSync, mkdtempSync, rmSync, existsSync } from 'node:fs'
import { registerHooks, stripTypeScriptTypes } from 'node:module'
import { tmpdir } from 'node:os'
import { resolve, join, dirname } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import assert from 'node:assert/strict'

const root = resolve(import.meta.dirname, '..')
const legacyVersion = '4.0.55'
const legacyRevision = '82082b4c32a037206b04cfa071ebbde67ec785dd'
const sha = 'a8c84016e8268c487e22aeea311e52d6ad7aaa273c80a81e5420bf3c64a5beed'
const currentUpstream = join(root, 'cc-switch/upstream/src/config/presetSearchAliases.ts')
const archive = join(root, 'codex-mobile/upstream/cc-switch-' + legacyVersion + '.tar.gz')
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
    ...['LICENSE', 'package.json', check, ...files].map(f => 'cc-switch-' + legacyRevision + '/' + f)])
  const read = file => readFileSync(join(dir, file), 'utf8')
  assert.equal(JSON.parse(read('package.json')).version, legacyVersion)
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

const currentSourceRoot = join(root, 'cc-switch/upstream/src')
const currentConfigModules = [
  'copilotConfig', 'piThinkingProfiles', 'piModelCatalog', 'workbuddyChatPresets',
  'piProviderPresets', 'copilotProviderPresets', 'mcodeProviderPresets', 'codexProviderPresets',
  'grokBuildProviderPresets', 'claudeProviderPresets', 'claudeDesktopProviderPresets',
  'codebuddyProviderPresets', 'geminiProviderPresets', 'hermesProviderPresets',
  'openclawProviderPresets', 'opencodeProviderPresets', 'zcodeProviderPresets',
  'dshProviderPresets', 'kimiProviderPresets', 'ompProviderPresets', 'qoderProviderPresets',
  'workbuddyProviderPresets',
]

function upstreamTsUrl(base) {
  for (const path of [base + '.ts', join(base, 'index.ts')]) {
    if (existsSync(path)) return pathToFileURL(path).href
  }
  return null
}

async function currentUpstreamModules() {
  const packageJson = JSON.parse(readFileSync(join(root, 'cc-switch/upstream/package.json'), 'utf8'))
  assert.equal(packageJson.version, '4.0.63', 'vendored CC Switch release mismatch')
  registerHooks({
    resolve(specifier, context, nextResolve) {
      let target = null
      if (specifier.startsWith('@/')) {
        target = upstreamTsUrl(resolve(currentSourceRoot, specifier.slice(2)))
      } else if (specifier.startsWith('.') && context.parentURL?.startsWith('file:')) {
        const parent = fileURLToPath(context.parentURL)
        if (parent.endsWith('.ts') && !/\.[cm]?[jt]sx?$/.test(specifier)) {
          target = upstreamTsUrl(resolve(dirname(parent), specifier))
        }
      }
      return nextResolve(target ?? specifier, context)
    },
    load(url, context, nextLoad) {
      if (url.startsWith('file:') && fileURLToPath(url).endsWith('.ts')) {
        const source = readFileSync(fileURLToPath(url), 'utf8')
          .replace(/import\s*\{\s*ProviderCategory\s*\}\s*from\s*(["'][^"']+["']);/g,
            'import type { ProviderCategory } from $1;')
        return {
          format: 'module',
          source: stripTypeScriptTypes(source, { mode: 'transform', sourceUrl: url }),
          shortCircuit: true,
        }
      }
      return nextLoad(url, context)
    },
  })

  const modules = {}
  for (const name of currentConfigModules) {
    const url = pathToFileURL(join(currentSourceRoot, 'config', name + '.ts')).href
    Object.assign(modules, await import(url))
  }
  const utils = await import(pathToFileURL(join(currentSourceRoot, 'utils/codexConfigUtils.ts')).href)
  for (const name of [
    'codexApiFormatFromWireApi', 'extractCodexWireApi', 'extractCodexBaseUrl', 'extractCodexModelName',
  ]) modules[name] = utils[name]
  modules.anthropicBase = readFileSync(
    join(root, 'cc-switch/upstream/src-tauri/src/services/stream_check.rs'), 'utf8',
  ).match(/Some\("(https:\/\/api\.anthropic\.com)"\)/)?.[1]
  assert(modules.anthropicBase, 'CC Switch Anthropic SDK default endpoint was not found')
  return modules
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

function readSearchAliases() {
  const source = readFileSync(currentUpstream, 'utf8')
  const object = source.match(/export const PRESET_SEARCH_ALIASES\s*:\s*Record<string, string>\s*=\s*(\{[\s\S]*?\n\})\s*;/)?.[1]
  assert(object, 'CC Switch upstream preset search aliases are unavailable')
  return new Function('return (' + object + ')')()
}

function sourceMetadata(model) {
  if (!model || typeof model !== 'object' || Array.isArray(model)) return {}
  const result = {}
  const contextWindow = model.contextWindow ?? model.context_length ?? model.max_context_size ?? model.maxInputTokens ?? model.limit?.context
  const maxOutputTokens = model.maxOutputTokens ?? model.maxTokens ?? model.limit?.output
  if (Number.isSafeInteger(contextWindow) && contextWindow > 0) result.contextWindow = contextWindow
  if (Number.isSafeInteger(maxOutputTokens) && maxOutputTokens > 0) result.maxOutputTokens = maxOutputTokens
  const capabilities = model.capabilities
  const reasoning = model.reasoning ?? model.supportsReasoning ??
    (Array.isArray(capabilities) ? capabilities.includes('thinking') :
      capabilities && typeof capabilities === 'object' ? capabilities.thinking != null : undefined)
  if (typeof reasoning === 'boolean') result.reasoning = reasoning
  else if (reasoning !== undefined) result.reasoning = Boolean(reasoning)
  const list = value => {
    const values = Array.isArray(value) ? value : value && typeof value === 'object'
      ? Object.entries(value).filter(([, v]) => v != null && v !== false).map(([k]) => k) : []
    return [...new Set(values.filter(x => typeof x === 'string' && x.trim()).map(x => x.trim()))]
  }
  let input = list(model.inputModalities ?? model.input ?? model.modalities?.input)
  if (!input.length && (model.supportsImages === true || capabilities?.vision === true ||
      Array.isArray(capabilities) && capabilities.includes('image_in'))) input = ['text', 'image']
  else if (!input.length && model.supportsImages === false) input = ['text']
  const output = list(model.outputModalities ?? model.output)
  const reasoningEfforts = list(model.reasoningEfforts ?? model.reasoningLevels ?? model.support_efforts ??
    model.reasoning?.supportedEfforts ?? model.capabilities?.thinking?.supportedEffortLevels ?? model.capabilities?.thinking?.modes)
  if (input.length) result.inputModalities = input
  if (output.length) result.outputModalities = output
  if (reasoningEfforts.length) result.reasoningEfforts = reasoningEfforts
  return result
}

function collect(m, searchAliases) {
  const rows = new Map()
  function add(p, url, api, models, sourceClient) {
    const protocol = protocols.get(api)
    if (!protocol || p.hidden || p.providerType || p.requiresOAuth || p.isCustomTemplate) return
    const baseUrl = endpoint(url, protocol)
    if (!baseUrl) return
    const name = p.name.trim()
    for (const input of models) {
      const raw = typeof input === 'string' ? input :
        input?.id ?? input?.model ?? input?.upstreamModel ?? input?.providerKey
      const model = raw?.trim().replace(/\[1m\]$/i, '')
      if (!model || !/^[\w][\w.+:/-]*$/.test(model) ||
          /^(?:auto|default|model|custom|placeholder|example|your[-_].*)$/i.test(model)) continue
      // Match SolProviderGateway.isAllowedDeepSeekModel without silently changing the selected id.
      if ((/deepseek/i.test(model) || new URL(baseUrl).hostname === 'api.deepseek.com') &&
          !/^(?:deepseek-flash|deepseek-v4\.1-flash|deepseek-v41-flash|deepseek-v4\.1flash|deepseek-v4-1-flash)$/i.test(model.split('/').at(-1))) continue
      const key = [baseUrl, protocol, model].join(' ')
      const declaredAlias = typeof input === 'object' && input
        ? (input.alias ?? input.name ?? input.displayName ?? input.display_name) : null
      const modelAliases = typeof declaredAlias === 'string' && declaredAlias.trim() && declaredAlias.trim() !== model &&
        declaredAlias.trim().length < 128 && !/[\p{Cc}{}<>]|https?:|(?:sk|key)-[a-z0-9]{16,}/iu.test(declaredAlias)
        ? [declaredAlias.trim()] : []
      const entry = rows.get(key) || {
        name, kind: kind(p, baseUrl), baseUrl, protocol, model,
        sourceClients: [], searchAliases: [], modelAliases: [], modelMetadata: {},
      }
      if (!entry.sourceClients.includes(sourceClient)) entry.sourceClients.push(sourceClient)
      const providerAliases = searchAliases[name]?.trim()
      if (providerAliases && !entry.searchAliases.includes(providerAliases)) entry.searchAliases.push(providerAliases)
      for (const alias of modelAliases) if (!entry.modelAliases.includes(alias)) entry.modelAliases.push(alias)
      Object.assign(entry.modelMetadata, sourceMetadata(input))
      rows.set(key, entry)
    }
  }
  for (const p of [...m.codexProviderPresets, ...m.grokBuildProviderPresets]) {
    const api = p.apiFormat || m.codexApiFormatFromWireApi(m.extractCodexWireApi(p.config))
    add(p, m.extractCodexBaseUrl(p.config), api,
      [m.extractCodexModelName(p.config), ...(p.modelCatalog || [])],
      m.codexProviderPresets.includes(p) ? 'codex' : 'grok-build')
  }
  for (const p of m.copilotProviderPresets) {
    const { provider, models } = p.settingsConfig
    add(p, provider.baseUrl, m.copilotApiFormatOf(provider), models, 'copilot')
  }
  for (const p of [...m.piProviderPresets, ...m.workbuddyChatPresets, ...m.openclawProviderPresets,
      ...m.mcodeOnlyPiPresets, ...m.hermesProviderPresets]) {
    const s = p.settingsConfig
    add(p, s.baseUrl || s.base_url, s.api || s.api_mode, s.models || [],
      m.piProviderPresets.includes(p) ? 'pi' : m.workbuddyChatPresets.includes(p) ? 'workbuddy' :
        m.openclawProviderPresets.includes(p) ? 'openclaw' : m.mcodeOnlyPiPresets.includes(p) ? 'mcode' : 'hermes')
  }
  for (const p of m.mcodeProviderPresets || []) {
    const s = p.settingsConfig
    add(p, s.options?.baseURL, s.api || s.api_mode,
      Object.entries(s.models || {}).map(([id, model]) => ({ id, ...model })), 'mcode')
  }
  for (const p of m.workbuddyProviderPresets || []) {
    const s = p.settingsConfig
    add(p, s.url, 'openai', s.models || [], 'workbuddy')
  }
  for (const p of m.dshProviderPresets || []) {
    const s = p.settingsConfig
    add(p, s.options?.baseURL, s.api || s.kind,
      Object.entries(s.models || {}).map(([id, model]) => ({ id, ...model })), 'dsh')
  }
  for (const p of m.kimiProviderPresets || []) {
    const s = p.settingsConfig
    add(p, s.provider?.base_url, 'openai', Object.values(s.models || {}), 'kimi')
  }
  for (const p of m.ompProviderPresets || []) {
    const s = p.settingsConfig
    add(p, s.baseUrl || s.base_url, s.api || s.api_mode, s.models || [], 'omp')
  }
  for (const p of m.qoderProviderPresets || []) {
    const s = p.settingsConfig
    add(p, s.baseUrl || s.base_url, s.protocol || 'openai', s.models || [s.model], 'qoder')
  }
  for (const p of [...m.opencodeProviderPresets, ...m.zcodeProviderPresets]) {
    const s = p.settingsConfig
    add(p, s.options?.baseURL, s.npm || s.kind,
      Object.entries(s.models || {}).map(([id, model]) => ({ id, ...model })),
      m.opencodeProviderPresets.includes(p) ? 'opencode' : 'zcode')
  }
  for (const p of m.codebuddyProviderPresets) {
    const { url } = p.settingsConfig
    if (url?.endsWith('/chat/completions')) add(p, url, 'openai', [{ ...p.settingsConfig, providerKey: p.providerKey }], 'codebuddy')
  }
  for (const p of m.providerPresets) {
    const env = p.settingsConfig?.env || {}
    add(p, env.ANTHROPIC_BASE_URL, p.apiFormat || 'anthropic', [
      env.ANTHROPIC_MODEL, env.ANTHROPIC_DEFAULT_OPUS_MODEL, env.ANTHROPIC_DEFAULT_SONNET_MODEL,
      env.ANTHROPIC_DEFAULT_HAIKU_MODEL, env.ANTHROPIC_SMALL_FAST_MODEL, env.CLAUDE_CODE_SUBAGENT_MODEL,
    ], 'claude')
  }
  for (const p of m.claudeDesktopProviderPresets) {
    add(p, p.baseUrl, p.apiFormat, p.modelRoutes || [], 'claude-desktop')
  }
  for (const p of m.geminiProviderPresets) {
    const env = p.settingsConfig?.env || {}
    add(p, p.baseURL || env.GOOGLE_GEMINI_BASE_URL, 'gemini_native', [p.model, env.GEMINI_MODEL, ...(p.agyModels || [])], 'gemini')
  }
  // The official Claude card delegates endpoint selection to the client. Use
  // CC Switch's own Anthropic SDK default and only role IDs also found as real
  // Messages model IDs, never desktop-only aliases or OAuth settings.
  const official = m.providerPresets.find(p => p.isOfficial && p.name === 'Claude Official')
  const ids = new Set([...rows.values()].filter(p => p.protocol === 'anthropic').map(p => p.model))
  add(official, m.anthropicBase, 'anthropic', Object.values(m.CLAUDE_DESKTOP_ROLE_ROUTE_IDS).filter(id => ids.has(id)), 'claude')

  // Alphabetic order ignores upstream commercial placement and is locale-independent.
  return [...rows.values()].sort((a, b) => {
    const key = p => [p.name.toLowerCase(), p.baseUrl, p.protocol, p.model].join(' ')
    return key(a) < key(b) ? -1 : key(a) > key(b) ? 1 : 0
  })
}

function mergeCatalog(legacyRows, currentRows) {
  const merged = new Map(legacyRows.map(row => [[row.baseUrl, row.protocol, row.model].join(' '), structuredClone(row)]))
  let overlap = 0
  for (const row of currentRows) {
    const key = [row.baseUrl, row.protocol, row.model].join(' ')
    const existing = merged.get(key)
    if (!existing) {
      merged.set(key, structuredClone(row))
      continue
    }
    overlap++
    for (const field of ['sourceClients', 'searchAliases', 'modelAliases']) {
      existing[field] = [...new Set([...existing[field], ...row[field]])]
    }
    // Prefer the current release's declared capabilities for exact route/model matches.
    Object.assign(existing.modelMetadata, row.modelMetadata)
  }
  const rows = [...merged.values()].sort((a, b) => {
    const key = p => [p.name.toLowerCase(), p.baseUrl, p.protocol, p.model].join(' ')
    return key(a) < key(b) ? -1 : key(a) > key(b) ? 1 : 0
  })
  return { rows, overlap, added: rows.length - legacyRows.length, removed: 0 }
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
    assert.deepEqual(Object.keys(row), [
      'name', 'kind', 'baseUrl', 'protocol', 'model',
      'sourceClients', 'searchAliases', 'modelAliases', 'modelMetadata',
    ])
    assert.equal(endpoint(row.baseUrl, row.protocol), row.baseUrl)
    assert(!/[\p{Cc}{}<>]|https?:|(?:sk|key)-[a-z0-9]{16,}/iu.test(row.name + ' ' + row.model))
    assert(row.sourceClients.length > 0)
    assert(!/(?:sk-[a-z0-9]{20,}|AIza[0-9A-Za-z_-]{20,}|(?:api[_-]?key|token)[=: ]+[A-Za-z0-9_-]{20,})/i.test(
      JSON.stringify([row.name, row.model, row.sourceClients, row.searchAliases, row.modelAliases, row.modelMetadata]),
    ), 'credential-like value in public preset metadata')
    assert(row.searchAliases.every(x => typeof x === 'string' && !/[\p{Cc}{}<>]|https?:|(?:sk|key)-[a-z0-9]{16,}/iu.test(x)))
    assert(row.modelAliases.every(x => typeof x === 'string' && !/[\p{Cc}{}<>]|https?:|(?:sk|key)-[a-z0-9]{16,}/iu.test(x)))
    assert(Object.values(row.modelMetadata).every(x => typeof x === 'boolean' || Number.isSafeInteger(x) && x > 0 ||
      Array.isArray(x) && x.every(y => typeof y === 'string' && y.length < 100)))
  }
  for (const [host, api, model] of [
    ['api.deepseek.com', 'openai', 'deepseek-flash'], ['api.openai.com', 'openai_responses'],
    ['api.anthropic.com', 'anthropic'], ['generativelanguage.googleapis.com', 'gemini'],
    ['openrouter.ai', 'openai'], ['api.moonshot.cn', 'openai'], ['localhost', 'openai'],
  ]) assert(rows.some(p => new URL(p.baseUrl).hostname === host && p.protocol === api && (!model || model === p.model)), host)
  for (const client of ['dsh', 'kimi', 'omp', 'qoder', 'workbuddy']) {
    assert(rows.some(row => row.sourceClients.includes(client)), 'missing CC Switch client catalog: ' + client)
  }
}

assert(process.argv.length === 2 || process.argv.length === 3 && process.argv[2] === '--check',
  'Usage: node scripts/solnext-cc-switch-presets.mjs [--check]')
const verify = process.argv[2] === '--check'
const dir = mkdtempSync(join(tmpdir(), 'solnext-presets-'))
try {
  const { modules: legacyModules, license } = await upstream(dir)
  assert(license.startsWith('MIT License\n\nCopyright (c) 2025 Jason Young'))
  const currentModules = await currentUpstreamModules()
  const currentLicense = readFileSync(join(root, 'cc-switch/upstream/LICENSE'), 'utf8')
  assert.equal(currentLicense, license, 'vendored and compatibility snapshot licenses differ')
  const aliases = readSearchAliases()
  const legacyRows = collect(legacyModules, aliases)
  const canonicalRows = collect(currentModules, aliases)
  const { rows, overlap, added, removed } = mergeCatalog(legacyRows, canonicalRows)
  assert(rows.length > legacyRows.length, 'v4.0.63 did not add any canonical preset rows')
  check(currentModules, rows)
  const json = '[\n' + rows.map(p => '  ' + JSON.stringify(p)).join(',\n') + '\n]\n'
  if (!verify) mkdirSync(output, { recursive: true })
  for (const [file, text] of [['cc-switch-presets.json', json], ['cc-switch-LICENSE.txt', license]]) {
    const path = join(output, file)
    if (verify) assert(readFileSync(path, 'utf8') === text, 'stale mobile asset: ' + file)
    else writeFileSync(path, text)
  }
  const counts = Object.fromEntries(Object.entries(Object.groupBy(rows, row => row.protocol))
    .map(([k, items]) => [k, items.length]))
  console.log('CC Switch legacy', legacyVersion, 'canonical 4.0.63', verify ? 'verified' : 'generated',
    'legacy=' + legacyRows.length, 'canonical=' + canonicalRows.length, 'overlap=' + overlap,
    'added=' + added, 'removed=' + removed, 'combined=' + rows.length,
    new Set(rows.map(r => r.name)).size, 'names,', new Set(rows.map(r => new URL(r.baseUrl).hostname)).size,
    'hosts', counts)
} finally {
  rmSync(dir, { recursive: true, force: true })
}
