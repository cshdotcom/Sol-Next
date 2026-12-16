# codex go Open-Source Plugin Ecosystem (`sol-plugin.json` v1)

Welcome developers! **codex go** is built around an open, Apache-2.0 **Everything-is-a-Plugin** ecosystem. With a single JSON manifest (`sol-plugin.json`), your plugin integrates directly into codex go's autonomous agent, slash commands, multi-screen parallel engine, and remote MCP tool host — and becomes 1-tap installable in the in-app **Plugin Plaza (`开源插件广场`)**.

The [offline Node SDK](sdk/README.md) provides scaffolding, validation, credential checks, importable builds, registry generation and CI examples without external dependencies. [中文开发指南](sdk/README.zh-CN.md)说明了 `/hub` 导入、HTTP 工具和实际托管方式。The existing example and registry below are retained.

## Quick Start (3 Steps)

1. Copy [`example-plugin/sol-plugin.json`](./example-plugin/sol-plugin.json) into a new folder `plugins/<your-plugin-id>/sol-plugin.json`.
2. Fill in your unique `id`, `name`, `tagline`, optional remote HTTPS `mcpEndpointUrl`, `slashCommands`, `systemPromptRule`, and `quickActions`.
3. Either:
   - Submit directly inside the codex go app via **Settings → Open-Source Plugin Plaza → `+ Submit Plugin`**, **OR**
   - Open a Pull Request adding your manifest to [`plugins/registry.json`](./registry.json) — merged plugins appear automatically worldwide!

## Manifest Schema (`sol-plugin.json`)

| Field | Required | Description |
|---|---|---|
| `id` | Yes | Unique reverse-DNS ID (`^[a-z0-9][a-z0-9._-]{3,63}$`), e.g. `dev.alice.arxiv-reader` |
| `name` | Yes | Display name (2–36 chars) |
| `tagline` | Yes | One-sentence summary (≥ 6 chars) |
| `description` | No | Full Markdown/text description |
| `version` | No | SemVer string (default `1.0.0`) |
| `authorName` / `authorHandle` | No | Your developer name and `@handle` |
| `category` | No | `productivity`, `developer`, `ai_tools`, `mcp`, `automation`, or `life` |
| `kind` | No | `skill_pack`, `mcp`, `workflow`, or `action_bundle` |
| `mcpEndpointUrl` | No | HTTPS Remote MCP server URL (auto-registered into codex go's MCP host on install!) |
| `slashCommands` | No | Array of slash commands (e.g. `["/brief", "/digest"]`) |
| `systemPromptRule` | No | Concise behavioral/tool rule injected whenever the plugin is enabled |
| `quickActions` | No | Array of `{ "label": "...", "prompt": "..." }` 1-tap launch buttons |

## Security & Trust Rules

- Remote MCP endpoints **must** use `https://`.
- Never embed private API keys or credentials inside `sol-plugin.json` — use official OAuth 2.1 or user-configured keys.
- All plugins in `registry.json` are reviewed under Apache-2.0 / MIT open-source licenses.
