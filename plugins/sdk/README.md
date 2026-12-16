# codex go plugin SDK

[简体中文](README.zh-CN.md) · [Existing plugin documentation](../README.md)

Use Node 22 or later. There are no npm dependencies. All CLI commands work offline. They create, validate, package and inspect files without making HTTP requests, uploading plugins, starting a server or changing a phone.

Run these commands from the codex go repository root. The existing registry and example plugin remain intact.

```sh
node plugins/sdk/sol.mjs init plugins/my-tool \
  --id dev.yourname.my-tool --name 'My tool' --template get
node plugins/sdk/sol.mjs validate plugins/my-tool
node plugins/sdk/sol.mjs build plugins/my-tool/sol-plugin.json \
  --out plugins/sdk/dist/my-tool
node plugins/sdk/sol.mjs registry plugins/my-tool plugins/sdk/examples \
  --out plugins/sdk/dist/registry.json
node --test plugins/sdk/sol.test.mjs
```

`init` offers `get`, `post`, `rpc` and `skill` templates. It creates a new directory. `build` emits a complete importable `sol-plugin.json` and its SHA-256 checksum. `registry` accepts manifest files, existing catalogs or directories containing manifests, sorts entries by ID and rejects duplicate IDs. Output is deterministic. Each import is limited to 512 KiB and each catalog to 100 entries. Choose output paths separate from source files.

The built manifest resets self-asserted verification, download and star counts. It carries the developer's actual rule, endpoints and quick actions without truncation. Maintainers decide which submissions enter their catalogs.

## Runtime contract

Validation follows `SolPluginPlazaSpec.SolPluginManifest` and `SolHttpTool` in this repository. It checks required fields, UTF-16 lengths, collection sizes, tool identifiers, methods and public HTTPS URL syntax. Unknown fields produce warnings because the runtime ignores them.

| Field | Limit |
| --- | --- |
| `id` | 4–64 lowercase letters, digits, dots, underscores or hyphens |
| `name` | 2–36 UTF-16 characters after trimming |
| `tagline` | At least 6 characters after trimming, at most 1024 total |
| `description`, `systemPromptRule` | At most 65536 characters each |
| `quickActions` | Up to 32 actions, labels up to 120 and prompts up to 32000 |
| `httpTools` | Up to 32 tools with case-insensitively unique names |
| `permissions`, `slashCommands` | Up to 64 strings each |
| HTTP tool input | One named string, up to 16384 characters |

A manifest needs an agent rule, a quick action, a remote MCP endpoint or an HTTP tool. Permission declarations help users review the plugin. Actual execution still uses codex go's existing permissions and confirmation rules.

The SDK detects common API-key formats, credential fields, private keys and credentials embedded in URLs. Diagnostics identify the field without printing the secret. Custom secrets can escape pattern-based detection, so review the complete artifact before publishing. Store server credentials in your hosting platform's Secret configuration and let users supply any required bearer token in codex go's tool panel.

Offline validation performs no DNS lookups. codex go checks resolved addresses again when fetching manifests or calling tools. A successful validation does not prove endpoint availability. Use a final public HTTPS URL that returns the file directly.

## GET, POST and JSON-RPC examples

[Public GET](examples/public-get/sol-plugin.json) uses GitHub repository search. [Public POST](examples/public-post/sol-plugin.json) uses httpbin to echo harmless test text. These endpoints were not contacted during offline validation and may enforce rate limits.

```sh
node plugins/sdk/sol.mjs request \
  plugins/sdk/examples/public-get/sol-plugin.json repositories \
  --input 'android assistant'
node plugins/sdk/sol.mjs request \
  plugins/sdk/examples/public-post/sol-plugin.json echo \
  --input 'Harmless sample text'
```

`request` prints a request preview without sending it. GET encodes the user input under the configured query argument. POST sends an object containing that one argument. The runtime does not automatically attach conversation history or device files.

[JSON-RPC](examples/json-rpc/sol-plugin.json) is a template for your own server. Replace `https://example.com/rpc` before using it. A `JSON-RPC` HTTP tool calls one method. Remote MCP servers use the separate `mcpEndpointUrl` manifest field and must implement MCP.

```json
{"jsonrpc":"2.0","id":1,"method":"text.inspect","params":{"text":"hello"}}
```

The response must return the same ID, include `result` and omit `error`.

```json
{"jsonrpc":"2.0","id":1,"result":{"utf16Length":5,"codePoints":5,"lines":1}}
```

codex go's HTTP runner does not follow redirects or retry writes. Calls have a 15-second overall timeout and a 256 KiB response limit. Optional bearer authentication is entered by the user and is not stored in the plugin manifest.

## Host your own service

[worker.mjs](worker.mjs) is a deployable Cloudflare Worker example with `/post` and `/rpc`. It reports text lengths and line counts without writing data. Importing the module starts no service.

To publish from your own development environment, copy it and `wrangler.toml.example` into a project, rename the configuration to `wrangler.toml`, choose a Wrangler version you have reviewed, and sign in to your own account. Set `SOL_PLUGIN_TOKEN` with `npx wrangler secret put SOL_PLUGIN_TOKEN`, then use `npx wrangler deploy`. Put the returned HTTPS hostname plus `/rpc` or `/post` in your manifest and build again. Users enter the corresponding bearer token when running the tool.

The example returns 503 until the server-side secret is configured and 401 for unauthenticated calls. This SDK does not include a hosted production service or execute deployment commands. Hosting terms and charges belong to the developer's platform account.

## Share the manifest

Commit the generated manifest to your public GitHub repository and share a raw file URL pinned to an actual commit.

```text
https://raw.githubusercontent.com/OWNER/REPOSITORY/COMMIT_SHA/sol-plugin.json
```

Replace every placeholder with a real value. GitHub Pages or another static HTTPS host can also serve manifests and catalogs. URLs must return UTF-8 JSON directly. Redirecting download links can be used to download a file manually, followed by codex go's local-file import.

GitHub Action artifacts and Release attachments can distribute JSON files. Uploading an artifact does not submit a plugin to the official catalog. For official discovery, open a pull request with the manifest and documentation and let maintainers review it. The SDK leaves the current official registry untouched.

## Import into codex go

1. Enter `/hub` and choose **Import**.
2. Paste a manifest, HTTPS URL, GitHub repository or registry URL and choose **Preview**. Use **Open file** for an offline JSON file.
3. Review the source, SHA-256, version, permissions and endpoints, then confirm installation.
4. Check the plugin's switch under **Installed**, enabling or disabling it when needed. The current first-install behavior may already enable it, so use the displayed state.
5. Select an HTTP tool, enter its input and optional bearer token, review the request and confirm. Review the result before choosing **Use as draft**.

Imported rule text is not itself a new user instruction. A remote MCP plugin still needs a compatible service and its required authentication.

## CI without automatic publication

Copy [plugin-ci.yml.example](plugin-ci.yml.example) to `.github/workflows/sol-plugin.yml` in your own repository and adjust paths if needed. It runs offline tests, validates manifests, creates a registry and uploads artifacts. It requires only repository read permission and does not deploy the service or publish the plugin.

The tests exercise validation boundaries, secret diagnostics, local URL rejection, request encoding, CLI creation and builds, deterministic catalogs, existing manifest compatibility and in-process Worker requests. They do not open sockets or use remote APIs.
