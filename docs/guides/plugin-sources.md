# 从不同来源导入插件、技能和接口

codex go 可以先读取来源清单，展示名称、内容类型、原始文档 SHA-256、使用要求和可导入部分，再由你选择要导入的项目。下载清单不会运行其中的命令、联系声明里的工具端点，或把清单交给模型。

## 可以提供哪些来源

| 来源 | 怎样提供 |
| --- | --- |
| GitHub 仓库 | 粘贴 `https://github.com/组织/仓库`，也可用 `组织/仓库` |
| GitHub 文件 | 提供 `blob/分支/路径/文件` 页面或 raw 文件地址 |
| GitHub 子目录 | 提供 `tree/分支/路径` 页面 |
| HTTPS 插件目录 | 提供以 `/` 结尾的目录地址 |
| HTTPS registry | 提供 JSON 清单地址，可包含多个内嵌条目或指向具体文件的来源链接 |
| 自托管来源 | 直接提供自己的 HTTPS 清单或目录。来源保留在本机，不交给第三方索引服务 |
| 本地内容 | 通过已有文件选择器读取内容后导入，或直接粘贴 JSON / SKILL.md |

仓库根目录按 `main`、`master` 查找 `sol-plugin.json`、`registry.json`、`SKILL.md`、`server.json` 和 `openapi.json`。指定子目录时只检查该目录。使用其它分支或带斜杠的分支名时，提供准确的 raw 文件地址。

registry 内嵌的清单直接解析。registry 中引用其它文件时，先展示可选择的来源，选择后才下载那份文件。网页跳转会要求提供最终文件地址，避免自动把查询参数或私有来源地址带到另一站点。当前不递归遍历 Git 仓库，不下载 ZIP、npm 包或容器。

## 格式与实际能力

| 格式 | 当前可导入部分 | 预览中会说明的条件 |
| --- | --- | --- |
| codex go 插件清单 | 技能规则、快捷动作、远程 MCP 端点和 `httpTools` 声明 | 校验现有 codex go 规范。来源自称的 verified、星标、下载数不会成为本机信任依据 |
| OpenClaw / ClawHub 的 SKILL.md | 带 `name`、`description` 头部和独立说明正文的技能 | 识别为对话技能。依赖脚本、附件、工具、环境变量或特定运行环境的技能先保留预览 |
| MCP Streamable HTTP | 公网 HTTPS 端点的连接配置 | 需连接后发现真实工具，可能还需在服务设置中授权 |
| MCP stdio / npm / 容器元数据 | 名称、类型和运行环境要求 | 需要配对电脑或兼容运行环境，本次导入不启动进程 |
| OpenAPI 3.x JSON | 下述简洁 GET / POST 工具子集 | 不支持的操作逐项留在预览里 |
| Swagger 2.0 JSON | 文档和操作列表 | 当前不转换成可调用工具 |

OpenClaw 技能使用 YAML 头部和 Markdown 说明，运行依赖可能来自 `metadata.openclaw.requires` 等字段。codex go 当前解析简单名称、描述和块状描述，不执行安装说明或注入环境变量。带附属文件的技能需要完整运行环境才能发挥全部作用。[OpenClaw 技能文档](https://docs.openclaw.ai/tools/skills)

MCP 的 stdio 需要启动子进程，Streamable HTTP 使用远程 HTTP 端点。二者在导入预览中分别列出，实际工具以连接后的发现结果为准。[MCP 传输规范](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports)

## 哪些 OpenAPI 操作能直接导入

每个可导入操作需要一个明确的公网 HTTPS server 地址，不含凭据、查询串、模板变量或路径变量。继承的授权声明也会检查。以下两种形态可转换为已有 `SolHttpTool`。

- GET 接收一个字符串 query 参数。用户输入成为这个参数的值。
- POST 接收一个 JSON 对象，只有一个字符串字段。用户输入成为这个字段的值。

需要多个参数、路径参数、上传文件、复杂 schema、外部引用或尚未配置的授权时，该项保留为接口预览。一个文档可以同时包含已适配工具和预览项目，界面会列出两者数量。最多导入 32 个简洁工具，同时预览最多 200 个操作。调用工具时才发送用户填写的参数，导入阶段不请求 `servers` 端点，也不读取外部 `$ref`。[OpenAPI 3.1 规范](https://spec.openapis.org/oas/v3.1.0)

下面是可适配的示例。

```json
{
  "openapi": "3.1.0",
  "info": {"title": "Public records", "version": "1.0"},
  "servers": [{"url": "https://example.com/api"}],
  "paths": {
    "/lookup": {
      "get": {
        "summary": "Look up a public record",
        "parameters": [
          {"name": "term", "in": "query", "schema": {"type": "string"}}
        ],
        "responses": {"200": {"description": "Result"}}
      }
    }
  }
}
```

这个示例导入后会生成 GET 工具，参数名为 `term`。`example.com` 是文档占位地址，不提供查询服务。

## 来源、校验与授权

SHA-256 对应读取到的完整原始 UTF-8 文档。它便于检查文件是否与给定版本一致，不能证明作者身份或功能质量。来源链接可附预期 SHA-256，下载不匹配时拒绝导入。

认证头、环境变量值和带凭据的端点不会被自动导入。需要的账号授权应在相应服务连接设置中配置。来源地址展示时去掉查询串，不对外提交来源列表，也不附带 codex go 账号、设备内容或模型密钥。

单份清单最大 512 KiB，单次最多预览 100 个插件项目。超过范围可以提供具体条目的独立文件。结构过深、损坏的 JSON、非 UTF-8 文件和普通 HTML 页面会明确提示。

## 开发接入

核心入口为 `ai.sol.next.core.plugins.SolPluginSources`，Android 界面负责用户选择和保存，解析器只返回预览。

```kotlin
val preview = SolPluginSources.preview(sourceOrPastedText)
val offline = SolPluginSources.importText(fileText, sourceLabel = "用户选择的文件")

for (entry in preview.entries) {
    // 显示 name、format、source、sha256、summary、requirements 和 previewText。
    // 仅 installable 且 manifest 非空的项目进入用户选定后的安装流程。
    val manifest = entry.manifest
}

// 用户选中 registry 里的来源后再读取，可同时核验发布方给出的摘要。
val ref = preview.sources.first()
val selected = SolPluginSources.preview(
    ref.url,
    expectedSha256 = ref.sha256.takeIf { it.isNotBlank() }
)
```

`Format` 包括 `SOL_MANIFEST`、`SKILL_MD`、`MCP_HTTP`、`MCP_STDIO` 和 `OPENAPI`。`Entry.operations` 在 OpenAPI 预览中带有方法、路径、描述和 `importable` 标记。`Preview.error` 是本次不能继续的原因，`warnings` 保留部分条目未转换的说明。取消下载会取消网络请求，不会把取消变成成功。
