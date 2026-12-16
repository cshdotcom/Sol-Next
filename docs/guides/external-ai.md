# 让其他 AI 调用 codex go

手机上的其他助手、开发工具和局域网里的电脑可以通过 codex go 的外部接口交办手机任务，再查询进度与结果。开发者可以使用 MCP Streamable HTTP、OpenAPI 描述或已有 REST 接口。外部任务继续经过 codex go 的会话路由、手机权限、接管和敏感操作确认。

这份指南描述当前源码中的协议入口。是否已包含在下载的安装包中，请核对对应发布说明。

## 在手机上开启

1. 在 codex go 的设置页打开「外部软件调用接口」。
2. 开启服务，保留默认的仅本机连接。默认地址为 `http://127.0.0.1:18790`，端口可修改。
3. 复制页面里的调用令牌，将它填写到你信任的 AI 客户端。可以随时重新生成令牌或关闭整个服务。
4. 同一台手机中的客户端使用本机地址。电脑访问时，需要用户主动开启「允许同局域网电脑调用」，再使用页面显示的局域网地址。

服务默认关闭。MCP、OpenAPI 和能力描述始终要求令牌，即便旧的「本机免密」选项已开启。这些新入口只接受请求头中的 `Authorization: Bearer …` 或 `X-Sol-Token`，不要把令牌写进 URL、日志或公开截图。

本机连接使用 HTTP。跨设备仅在自己信任的网络中启用现有 LAN 选项，不要将该端口直接映射到公网。

## 能力发现

| 入口 | 用途 |
| --- | --- |
| `GET /v1/capabilities` | 查询协议版本、MCP 地址和工具列表 |
| `GET /openapi.json` | 取得 OpenAPI 3.1.1 描述 |
| `POST /mcp` | MCP 初始化、列出工具、调用工具 |
| `POST /v1/run` | 使用已有 REST 入口提交任务 |
| `GET /v1/tasks/{id}` | 使用已有任务记录查询进度和回复 |
| `POST /v1/chat/completions` | 已有 OpenAI 兼容入口 |

为请求准备环境变量。`SOL_TOKEN` 使用手机设置页中复制的令牌。

```sh
export SOL_URL='http://127.0.0.1:18790'
export SOL_TOKEN='YOUR_SOL_TOKEN'

curl -fsS "$SOL_URL/v1/capabilities" \
  -H "Authorization: Bearer $SOL_TOKEN"

curl -fsS "$SOL_URL/openapi.json" \
  -H "Authorization: Bearer $SOL_TOKEN"
```

OpenAPI 客户端导入该地址时也需要携带认证头。描述中的相对服务器地址 `/` 指向提供此文件的同一主机和端口。

## MCP 连接参数

在支持 Streamable HTTP 的客户端里填写以下信息。不同客户端的配置文件结构可能不同，可直接在其添加服务器页面填写这些字段。

```json
{
  "name": "codex go",
  "transport": "streamable-http",
  "url": "http://127.0.0.1:18790/mcp",
  "headers": {
    "Authorization": "Bearer YOUR_SOL_TOKEN"
  }
}
```

设置页中的「MCP 连接」会生成当前地址与令牌的连接参数。电脑客户端要把地址改为手机页面显示的 LAN 地址。`localhost` 在电脑上代表电脑本身。

实现支持协议版本 `2025-11-25`，并能协商 `2025-06-18` 和 `2025-03-26`。请求使用 JSON-RPC 2.0。客户端的 `Accept` 头应同时包含 `application/json` 与 `text/event-stream`。当前实现返回 JSON，不创建服务端会话 ID，不保持 SSE 连接。`GET /mcp` 返回 405，已接受的通知返回 202 和空正文。这些行为对应 [MCP Streamable HTTP 规范](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports)。

先初始化，再发送 initialized 通知，随后调用工具。初始化及版本协商遵循 [MCP 生命周期定义](https://modelcontextprotocol.io/specification/2025-11-25/basic/lifecycle)。

```sh
curl -fsS "$SOL_URL/mcp" \
  -H "Authorization: Bearer $SOL_TOKEN" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  --data '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"my-phone-assistant","version":"1.0"}}}'

curl -fsS "$SOL_URL/mcp" \
  -H "Authorization: Bearer $SOL_TOKEN" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-11-25' \
  --data '{"jsonrpc":"2.0","method":"notifications/initialized"}'

curl -fsS "$SOL_URL/mcp" \
  -H "Authorization: Bearer $SOL_TOKEN" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-11-25' \
  --data '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
```

## 已开放的工具

| 工具 | 参数 | 行为 |
| --- | --- | --- |
| `sol_run` | `query` | 提交一条自然语言指令，立即返回外部任务 ID |
| `sol_task` | `task_id` | 查询这项任务的状态、回复和错误信息 |
| `sol_status` | 空对象 | 查询助手是否忙碌、是否由用户接管 |

`sol_run` 的指令上限为 4,000 个 UTF-16 字符，超限会拒绝调用，保留原指令供客户端调整。这个入口不接受任意 Shell、脚本、原始触控坐标或绕过确认的参数。模型能调用的动作仍受 codex go 当前账户、权限和执行流程约束。

`sol_run` 的返回表示已经受理。客户端应保留 `task_id`，用 `sol_task` 轮询，结合 `status`、`reply` 和 `error` 判断结果。等待登录或人工确认时，用户可以在手机上继续处理。不要因为 HTTP 请求结束、通知超时或等待网络响应就再次提交同一任务。

工具结果同时返回标准文本 `content` 和 `structuredContent`。`sol_task` 查不到记录时返回 `isError=true`，因为记录可能不存在或已不在当前进程保留范围。它不表示此前没有产生操作，也不是重新执行的依据。[MCP 工具结果定义](https://modelcontextprotocol.io/specification/2025-06-18/server/tools)说明了这两种结果形式。

```sh
curl -fsS "$SOL_URL/mcp" \
  -H "Authorization: Bearer $SOL_TOKEN" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-11-25' \
  --data '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"sol_run","arguments":{"query":"打开系统设置，查看剩余存储空间，不要修改设置"}}}'
```

从响应的 `result.structuredContent.task_id` 取得 ID，再填入查询请求。

```json
{
  "jsonrpc": "2.0",
  "id": 4,
  "method": "tools/call",
  "params": {
    "name": "sol_task",
    "arguments": {"task_id": "REPLACE_WITH_RETURNED_ID"}
  }
}
```

每次工具调用使用独立请求 ID。当前接口不支持 JSON-RPC 批量请求、MCP sampling、远程安装插件或 A2A 任务协议。标准工具列表只声明已经实现的能力。

## 手机上的其他 Android 助手

在自己的应用中配置网络权限和所需的本机 HTTP 连接规则，把网络请求放在后台线程。让用户在自己的设置页填写 codex go 的本机地址和令牌，妥善保存令牌。无需单独安装配套命令行工具，也无需启动额外代理服务。

下面使用 Android 常见的 OkHttp 与协程依赖。`payload` 是上面的 MCP JSON 正文。先执行初始化和 initialized，再发送 `tools/call`。

```kotlin
suspend fun callSolMcp(
    client: okhttp3.OkHttpClient,
    token: String,
    payload: String
): Pair<Int, String> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    val body = payload.toRequestBody("application/json".toMediaType())
    val request = okhttp3.Request.Builder()
        .url("http://127.0.0.1:18790/mcp")
        .header("Authorization", "Bearer $token")
        .header("Accept", "application/json, text/event-stream")
        .header("MCP-Protocol-Version", "2025-11-25")
        .post(body)
        .build()
    client.newCall(request).execute().use { response ->
        response.code to response.body?.string().orEmpty()
    }
}
```

该片段需要导入 `okhttp3.MediaType.Companion.toMediaType` 和 `okhttp3.RequestBody.Companion.toRequestBody`。处理空正文 202 时无需解析 JSON。原生客户端通常不需要发送 `Origin`，网页客户端发送的 Origin 会沿用服务的本机来源校验。提供 Origin 的请求只有通过该校验和令牌验证后才会进入这些接口。

## 调用错误

| 响应 | 客户端处理 |
| --- | --- |
| HTTP 401 | 提醒用户核对令牌，令牌轮换后需要更新客户端设置 |
| HTTP 403 | 来源不被接受，检查网页 Origin 和使用位置 |
| HTTP 405 | MCP 使用 POST，当前不提供 GET SSE 流 |
| HTTP 406 | 补齐 JSON 与 SSE 两种 Accept 类型 |
| HTTP 415 | 使用 `Content-Type: application/json` |
| HTTP 429 | 暂停重试，按响应里的等待时间处理认证失败锁定 |
| JSON-RPC `-32602` | 修正工具名或参数，原调用不会下发任务 |
| 工具结果 `isError=true` | 读取具体错误，核对任务状态后再决定如何继续 |

OpenAPI 文件采用 [OpenAPI 3.1.1 规范](https://spec.openapis.org/oas/v3.1.1.html)。开发者应以运行中的 `/v1/capabilities` 和 `/openapi.json` 为接口依据，不把一份旧说明当成已经获得的手机权限。
