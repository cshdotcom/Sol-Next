# codex go 插件开发工具包

[English](README.md) · [原有插件说明](../README.md)

这个工具包用 Node 22 或更新版本运行，没有 npm 依赖。创建插件、校验清单、生成请求预览、构建导入文件和汇总目录都在本机完成。CLI 不联网、不上传、不启动服务，也不修改手机。

下列命令从 codex go 仓库根目录运行。现有 `plugins/registry.json` 和 `plugins/example-plugin` 保留原样。

```sh
node plugins/sdk/sol.mjs help
node plugins/sdk/sol.mjs init plugins/my-tool \
  --id dev.yourname.my-tool --name 'My tool' --template get
node plugins/sdk/sol.mjs validate plugins/my-tool
node plugins/sdk/sol.mjs build plugins/my-tool/sol-plugin.json \
  --out plugins/sdk/dist/my-tool
node plugins/sdk/sol.mjs registry plugins/my-tool plugins/sdk/examples \
  --out plugins/sdk/dist/registry.json
```

`init` 支持 `get`、`post`、`rpc` 和 `skill` 模板。已有目录不会被覆盖。`build` 生成完整的 `sol-plugin.json` 与 `SHA256SUMS.txt`，不截断能力规则。`registry` 汇总单项清单或已有目录文件，按 ID 排序，拒绝重复 ID，输出可以离线导入的 `registry.json`。相同输入会得到相同输出，最多 100 个条目，每份导入文件不超过 512 KiB。输出目录应与源文件分开。

构建出的单项插件按未核验社区内容处理，`verified`、下载数和星标数会清零。维护者可以审阅之后再决定是否接纳到自己的目录。SDK 不授予官方认证。

## 与手机实现保持一致

校验依据为仓库中的 `SolPluginPlazaSpec.SolPluginManifest` 与 `SolHttpTool`。SDK检查必填字段、UTF-16 长度、列表数量、工具名、参数名、方法、大小和公共 HTTPS 地址格式。未知字段会给出提示，因为手机会忽略它们。权限声明是用户审阅信息，仍须使用手机已有的授权和执行流程。

| 项目 | 规则 |
| --- | --- |
| `id` | 4–64 位小写字母、数字、点、下划线或短横线 |
| `name` | 去除两端空白后 2–36 个 UTF-16 字符 |
| `tagline` | 去除两端空白后至少 6 字符，原文最多 1024 |
| `description`、`systemPromptRule` | 每项最多 65536 字符 |
| `quickActions` | 最多 32 项，标题最多 120，提示词最多 32000 |
| `httpTools` | 最多 32 项，名称忽略大小写后不能重复 |
| `slashCommands`、`permissions` | 每项最多 64 个字符串 |
| 单个 HTTP 工具输入 | 一个命名字符串，最多 16384 字符 |

插件必须至少提供能力规则、快捷操作、MCP 端点或 HTTP 工具。不要添加运行时不支持的任意脚本、安装命令或自定义请求头并期待自动执行。`kind: "mcp"` 的远程服务应提供实际 MCP 协议，`method: "JSON-RPC"` 则表示一个普通 JSON-RPC 方法，两者分别配置。

SDK 还会检查常见密钥格式、敏感字段、私钥块及 URL 中的凭据。错误只显示字段位置，不打印疑似密钥值。它无法识别所有自定义凭据，发布前仍需审阅完整清单。把访问令牌留在用户端或托管平台的 Secret 配置中，不要放入 JSON、Agent 规则、README 或 GitHub Action 明文变量。

本机检查不做 DNS 查询，也不证明远程服务已经在线。实际调用时，codex go 再验证 DNS 解析结果，拒绝非公网目标、跳转和超大响应。使用最终能直接返回 200 的 HTTPS 地址。

## HTTP 工具示例

[公开 GET 示例](examples/public-get/sol-plugin.json)使用 GitHub 公共仓库搜索，[公开 POST 示例](examples/public-post/sol-plugin.json)使用 httpbin 的 JSON 回显服务。这些示例未在本轮离线测试中请求远程服务，使用时需要网络，第三方服务可能限流。

只预览请求，不发送网络数据。

```sh
node plugins/sdk/sol.mjs request \
  plugins/sdk/examples/public-get/sol-plugin.json repositories \
  --input 'android assistant'

node plugins/sdk/sol.mjs request \
  plugins/sdk/examples/public-post/sol-plugin.json echo \
  --input 'This is harmless test text.'
```

GET 将输入编码为查询参数。POST 的请求体是一个 JSON 对象。只有用户在工具面板中输入的内容会成为该参数，清单不支持自动注入聊天记录或设备文件。

```json
{
  "name": "inspect",
  "endpoint": "https://YOUR_PUBLIC_HOST/rpc",
  "method": "JSON-RPC",
  "argument": "text",
  "rpcMethod": "text.inspect",
  "description": "Inspect user-entered text"
}
```

上面是字段结构说明，发布前将占位域名换成你的真实公网 HTTPS 地址。[可导入的 JSON-RPC 模板](examples/json-rpc/sol-plugin.json)也需要先替换 `example.com/rpc`。调用会发送以下消息，服务端必须回传相同 ID。

```json
{"jsonrpc":"2.0","id":1,"method":"text.inspect","params":{"text":"hello"}}
```

```json
{"jsonrpc":"2.0","id":1,"result":{"utf16Length":5,"codePoints":5,"lines":1}}
```

工具调用会复用当前 codex go HTTP 运行器。它不跟随重定向，不自动重试写请求，调用总超时为 15 秒，响应最多 256 KiB。JSON-RPC 响应必须包含 `result` 且没有 `error`。需要 Bearer 时，由用户在工具运行面板中填写，本次令牌不写入插件清单。

## 通过自己的 HTTPS 服务运行

[worker.mjs](worker.mjs)提供可部署的 POST 与 JSON-RPC 示例。它只返回输入文本的长度和行数，不写数据库，也不启动本地监听。

以下是开发者自行发布时使用的步骤，本工具包不会执行它们。

1. 把 `worker.mjs` 和 `wrangler.toml.example` 复制到自己的项目，将后者改名为 `wrangler.toml`。
2. 安装或调用自己审阅过版本的 Cloudflare Wrangler，登录自己的账号。
3. 用 `npx wrangler secret put SOL_PLUGIN_TOKEN` 写入服务端 Secret，再执行 `npx wrangler deploy`。
4. 将实际部署域名的 `/post` 或 `/rpc` 填入清单的 endpoint，重新校验和构建。用户调用时填写对应 Bearer。

Token 未配置时示例服务返回 503，未认证时返回 401。部署与实际托管费用由开发者自己的平台决定。仓库没有随包提供一个已经上线的 JSON-RPC 服务。

## 上传清单与目录

推荐把生成的 `sol-plugin.json` 提交到自己的公开 GitHub 仓库，然后提供该提交的原始文件地址。

```text
https://raw.githubusercontent.com/OWNER/REPOSITORY/COMMIT_SHA/sol-plugin.json
```

把 OWNER、REPOSITORY 和 COMMIT_SHA 换成实际值。固定提交和校验值便于用户核对版本。也可以在 GitHub Pages 或自己的静态 HTTPS 站点托管单项清单及目录。清单地址应直接返回 UTF-8 JSON，不能跳到登录页或重定向。

GitHub Release 或 Action Artifact 也能分享文件。遇到下载地址会跳转的情况，用户先下载 JSON，再从 codex go 选择文件导入。Artifact 成功上传只代表交付文件可下载，不代表自动进入官方插件广场。

如果希望被官方目录收录，提交一份包含清单与说明的 Pull Request，由维护者审阅。开发者工具包不会自动改动原有官方目录，也不保证任何提交立即获得收录。

## 在手机中安装和调用

1. 在对话输入 `/hub` 打开插件工作台，切到「导入」。
2. 粘贴 HTTPS 清单、GitHub 地址、目录地址或 JSON，点「预览」。离线时可选「从文件导入」。
3. 核对来源、SHA-256、版本、权限与工具 endpoint，再确认安装。
4. 在「已安装」中查看该插件的开关，按需启用或停用。首次安装的当前实现可能已启用，应以实际开关为准。
5. 选择 HTTP 工具，填写输入及需要的 Bearer，核对请求并确认运行。审阅返回内容后，可选择「带回草稿」继续使用。

导入规则不会直接成为用户指令。远程 MCP 插件还需要其服务兼容、网络和认证准备完成。停用与卸载行为以手机工作台显示的状态为准。

## 离线测试和 CI

```sh
node --test plugins/sdk/sol.test.mjs
node plugins/sdk/sol.mjs validate plugins/sdk/examples \
  plugins/example-plugin/sol-plugin.json plugins/registry.json
```

测试覆盖结构边界、秘密检测、私网地址、完整请求编码、脚手架与构建、重复 ID、目录可重现性、现有清单兼容和 Worker 的进程内调用。测试不会打开网络端口或请求远程 API。

[plugin-ci.yml.example](plugin-ci.yml.example)可复制到自己仓库的 `.github/workflows/sol-plugin.yml`。它使用 Node 执行测试、校验和构建，再上传 GitHub Action Artifact。工作流只有仓库读取权限，不自动发布、不部署手机应用。执行前检查仓库路径是否与示例相同。
