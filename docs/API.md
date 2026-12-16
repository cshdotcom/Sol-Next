# 手机与电脑共用模型额度

[English](#english) · [查看单价和估算费用](https://solnext.app/model-pricing.html?lang=zh) · [试一个手机任务](https://solnext.app/try.html?lang=zh&src=repo)

手机内使用托管模型，无需填写 API Key。在 codex go 侧边栏打开「模型设置 → 模型配置」，找到 **DeepSeek V4.1 Flash**，点「开通体验」并确认。有可用额度时，点「用于对话 → 同意并使用」，回到聊天页发送一句「把明天的读书计划分成三个 20 分钟的小任务」。也可以继续使用自配模型。

## 在其他工具中使用

1. 在手机的模型设置里打开「额度与优惠」。首次充值核账后展开 **API 接入**。国内当前采用人工核账，单次支付，不自动续费。核账未完成时请先核实订单，避免重复付款。
2. 给每个受信任的工具分别创建密钥，例如“工作电脑”。同时最多 5 把。创建时复制并安全保存，离开后无法再次查看完整密钥。如果列表尚未更新，稍后刷新。
3. 在支持自定义服务地址的客户端中选择 **OpenAI Chat Completions**，按下表填写。只支持 Responses 或其他协议的客户端不能直接使用。

| 客户端字段 | 设置 |
| --- | --- |
| Base URL | `https://api.solnext.app/v1` |
| 自动补全 /v1 的工具 | `https://api.solnext.app` |
| Model | `deepseek-v4.1-flash` |
| API Key | 刚刚为这个工具创建的密钥 |

在「用量」里核对手机和其他工具的消耗。它们共用余额，外部工具可能自动发起请求，建议先关掉后台自动执行。不要把密钥发到群聊、截图、第三方网页或代码仓库。若密钥遗失或泄露，请在「API 接入」撤销并为对应工具新建密钥。撤销后不能再用旧密钥发起请求。

**常见问题**　401 时检查密钥是否正确或已撤销。403 时检查充值是否已核实、服务状态是否已同步。额度不足时查看余额。429 时请降低调用频率。一次请求超时后先核对用量再决定是否重试。

## English

[Price calculator](https://solnext.app/model-pricing.html?lang=en) · [Try a phone task](https://solnext.app/try.html?lang=en&src=repo)

On the phone, open **Models → Profiles → DeepSeek V4.1 Flash**. Select **Get started**, confirm and choose **Use for chat** if credit is available. You can also use your own provider.

After your first verified top-up, open **Credit & offers → API access** from your phone. Mainland China top-ups are manually verified one-time payments. Create a separate key for each trusted client, up to five active keys. Copy the secret at creation. Stored labels and suffixes let you revoke individual keys later.

Select **OpenAI Chat Completions** with a custom Base URL of `https://api.solnext.app/v1` and model `deepseek-v4.1-flash`. If the client appends `/v1`, enter only the origin. Clients that require the Responses API cannot use this endpoint directly. Use a secure secret store to supply `CODEX_GO_API_KEY` to your own program. Do not share this key or put it in source control.

```python
import os
from openai import OpenAI

client = OpenAI(
    api_key=os.environ["CODEX_GO_API_KEY"],
    base_url="https://api.solnext.app/v1",
    max_retries=0,
)
print([model.id for model in client.models.list().data])
# This completion uses credit from the same account as the phone.
result = client.chat.completions.create(
    model="deepseek-v4.1-flash",
    messages=[{"role": "user", "content": "Suggest a 15-minute reading plan."}],
    max_tokens=256,
)
print(result.choices[0].message.content)
```

Only your own server or a trusted client should receive the key. Review **Usage** before retrying a timed-out completion. Revoke any lost key immediately. A revoked key cannot start another request. A 401 indicates an invalid key, a 403 can indicate that credit verification is pending, and a 429 means you should slow down.

Chongyang publishes codex go independently. The project is unaffiliated with OpenAI.
