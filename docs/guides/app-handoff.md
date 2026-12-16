# 与手机上的其他应用协作

在插件管理中打开“与手机应用协作”。输入文字，或主动点“粘贴输入”。选择已安装的目标应用，核对应用包名、接收方式和完整文本，再点“确认打开并传入文字”。codex go 会打开所选应用，后续账号、模型和网络设置由那款应用管理。

有三种接收方式。

| 方式 | 结果如何返回 |
| --- | --- |
| 可回传处理结果 | 应用支持下方 codex go 文本委托协议，完成后返回带本次请求标识的文字 |
| 系统文本处理 | 应用支持 Android `ACTION_PROCESS_TEXT`，完成后返回处理过的文本 |
| 普通分享 | 应用支持 Android `ACTION_SEND`，只能接收文字。需要在应用里复制结果，再回 codex go 主动读取剪贴板 |

返回内容先进入“结果预览”，可以核对和编辑。只有点“带回对话草稿”才带入发起时的对话；随后是否发送由用户决定。切换账号或对话后，旧结果不会自动带入新的对话。取消后保留输入，不把取消或普通分享返回当成任务已完成。

列表来自手机上声明了相应 Intent 的已启用、可访问应用，不预设 AI 品牌或包名。同一应用可以提供多种接收方式。未找到兼容应用时可以安装支持系统分享或文本处理的应用后刷新。剪贴板仅在点击相应按钮时读取纯文字。

当前适配器交换纯文本，单次最多 100,000 个 UTF-16 字符，以适配 Android Binder 传输容量。超长内容会提示处理，不会静默截断。附件、后台任务、任意指令执行和自动发消息不属于此协议。

## 开发者接入

应用声明一个能接收 `text/plain` 的导出 Activity。

```xml
<activity android:name=".TextHandoffActivity" android:exported="true">
    <intent-filter>
        <action android:name="ai.sol.next.action.HANDOFF_TEXT" />
        <category android:name="android.intent.category.DEFAULT" />
        <data android:mimeType="text/plain" />
    </intent-filter>
</activity>
```

codex go 会在用户确认后显式指向其选定的 Activity，传入以下 extras。

| 字段 | 类型与含义 |
| --- | --- |
| `ai.sol.next.extra.PROTOCOL_VERSION` | Int，当前为 1 |
| `ai.sol.next.extra.REQUEST_ID` | String，本次请求的唯一标识，返回时须原样带回 |
| `ai.sol.next.extra.TEXT` | String，用户确认的原始文本 |

接收端应先展示输入，让用户使用自己的应用完成处理。完成后返回同一请求标识、版本、状态和结果文本。

```kotlin
val requestId = intent.getStringExtra("ai.sol.next.extra.REQUEST_ID")
val result = Intent()
    .putExtra("ai.sol.next.extra.PROTOCOL_VERSION", 1)
    .putExtra("ai.sol.next.extra.REQUEST_ID", requestId)
    .putExtra("ai.sol.next.extra.STATUS", "ok")
    .putExtra("ai.sol.next.extra.RESULT_TEXT", reviewedText)
setResult(Activity.RESULT_OK, result)
finish()
```

取消时调用 `setResult(Activity.RESULT_CANCELED)`。也可回传匹配的请求标识、版本与 `STATUS=cancelled`。缺失标识、版本不兼容、非 `ok` 状态、空白或超长文本会显示明确提示，不会导入对话。

支持系统文本处理的现有应用可声明 `android.intent.action.PROCESS_TEXT`，读取 `Intent.EXTRA_PROCESS_TEXT`，并在 `RESULT_OK` 的返回 Intent 中设置同名字段。codex go 设置 `EXTRA_PROCESS_TEXT_READONLY=false`，用于接收改写结果。

宿主 UI 使用 `SolAppHandoffSheet(initialText, onDraftAccepted, onDismiss)`。回调仅在用户确认结果后执行，接入方应写入输入框草稿，避免在回调中发送消息、启动任务或执行返回文本中的指令。
