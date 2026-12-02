# 🔑 Sol Next 公开版模型与自带密钥（BYOK）配置指南

Sol Next 公开版（包名 `ai.sol.next`）开箱即提供 **`¥5.00` 公益体验额度** 便于上手体验，同时完全支持 **BYOK（自带任意云端或本地兼容模型 API Key）**。你填写的个人 API Key 仅通过 Android KeyStore 加密保存在本机私有存储中，所有自带线路请求均从你的手机直连所选服务商接口，零广告、零追踪。

> 公益资助说明：16 岁以下困难儿童、在校学生与一线教师如确有学习与科研需要，可发送邮件至 `chongyangzhang92@gmail.com` 申请额外公益体验额度。

---

## 一、配置自有主推理模型（对话与手机操作，30 秒完成）

1. 打开 Sol Next，点击首页顶部模型胶囊或侧边栏 **「模型与线路配置」**。
2. 选择预设服务商或手动填写任意兼容端点：

| 服务商 | Base URL | 推荐模型（Model ID） | 特点 |
|---|---|---|---|
| **DeepSeek 官方（推荐）** | `https://api.deepseek.com/v1` | 点击「拉取模型」选择 `deepseek-chat` | 性价比极高，中文与工具调用准确，响应迅速 |
| **OpenAI 官方** | `https://api.openai.com/v1` | `gpt-4.1-mini` / `gpt-4o` | 通用推理与视觉看屏均衡 |
| **OpenRouter** | `https://openrouter.ai/api/v1` | `deepseek/deepseek-chat` / `google/gemini-2.5-flash` | 一个 Key 自由切换全球主流模型 |
| **硅基流动 SiliconFlow** | `https://api.siliconflow.cn/v1` | `deepseek-ai/DeepSeek-V3` | 国内直连流畅，兼容 OpenAI 接口 |
| **阿里云通义千问** | `https://dashscope.aliyuncs.com/compatible-mode/v1` | `qwen-plus` / `qwen-vl-max` | 国内高稳定，中文与多模态看屏表现出色 |
| **任意自定义 / 局域网端点** | 填写你的 `https://.../v1` 或局域网地址 | 填写对应模型名 | 兼容标准 OpenAI / Anthropic / Gemini 协议与自建服务 |

3. 粘贴你的 API Key，点击 **「保存并测速」**。看到连通延迟提示即生效，无需重启 App。

---

## 二、配置 AI 接打电话实时语音（可选）

打开左上角侧边栏 → **「AI 接打电话助手」** → **「代接设置」** → 展开自定义实时语音凭据，支持以下协议：

1. **豆包实时语音（Volcengine Seeduplex 3.0，推荐中文通话）**
   - 协议选择：`豆包 Seeduplex 3.0`
   - 填入你在火山引擎控制台申请的 `App ID` 与 `Access Key`。
2. **OpenAI Realtime API**
   - 协议选择：`OpenAI Realtime`
   - 填入支持 Realtime WebSocket 的 OpenAI API Key。

配置完成后，回到「拨打与通话」页点击 **「一键全链路就绪」**，即可自动完成系统伴侣权限授权、音频通道自检与实时语音握手验证。

---

## 三、常见问题

- **为什么测速提示 HTTP 401 / 403？**
  请检查 API Key 是否完整复制（不要多出空格），以及对应账号余额是否充足。
- **为什么提示 HTTP 404？**
  请确认 Base URL 以 `/v1`（或服务商要求的兼容路径，如通义千问 `/compatible-mode/v1`）结尾，不要额外多写 `/chat/completions`。
- **想看屏识别纯图片/游戏画面怎么选模型？**
  填入支持视觉多模态（Vision / `image_url`）的模型 ID（例如 `gpt-4o-mini`、`qwen-vl-max`、`gemini-2.5-flash` 等）即可获得最佳看屏与游戏接管体验；即便使用纯文本模型，Sol Next 端侧也内置 1280p 视觉文字识别与页面定位能力，依然可顺畅操作绝大多数 App。
