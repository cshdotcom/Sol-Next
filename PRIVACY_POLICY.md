# codex go privacy notice

[Read the full privacy notice for codex go on Android](https://solnext.app/privacy.html?lang=en) · [查看当前版本的完整中文隐私说明](https://solnext.app/privacy.html?lang=zh)

## Android v0.3.9 · Build 1128 · December 31, 2026

The public Android app requires a codex go account even if you use your own model. This login is separate from your ChatGPT or other model provider account. You can choose a model in CC Switch or opt in to the hosted chat service. Device permissions and voice settings are separate choices.

### Public notices

While the home or sign-in screen is open, the Android app periodically checks dl.solnext.app for public notices. The server receives connection information such as your IP address. The request does not include your account, device ID or cookies. The app saves notices and remembers which ones you dismissed on your device. It sends no read receipts for these notices.

### Speech and chat

**Starting voice chat.** Tap “Talk with Codex” in a regular chat to start listening. If Android asks for microphone access, allowing it starts the session. With the default settings and no separate voice model, the app uses DeepSeek speech when available, even with your own text model.

**Audio and reply text.** The codex go voice service verifies your app session. It forwards microphone clips to DeepSeek for transcription and the text to be read aloud for speech synthesis. To enforce limits, the service records requests per minute and daily totals for audio duration and text units under a pseudonymous account identifier.

**The current chat.** The app automatically sends recognized messages to the current chat. Your chosen model receives the transcript and generates the reply under its usual terms. A remote model may also receive a screenshot when you ask about a shared screen.

**Managed model requests.** When you choose a built-in model, Codex Go routes your request through its billing gateway and a third-party relay to the selected model service. The request can include the conversation, attachments, tool results and task screenshots. You can switch to your own provider in Model Settings.

**Other voice services.** If you choose a separate voice model, its provider may receive audio for transcription or text for readout. Speech processing depends on your settings, device support and service availability. Even when the phone handles speech processing, a remote chat model can receive the transcript.

**Floating window.** With an empty message box, voice can send questions during screen sharing or instructions during control. Otherwise, dictation fills in the message box for review. A speech service, including DeepSeek via codex go, may receive audio for transcription before you confirm sending the text.

**Your controls.** Tap the voice button again to stop. You can type instead or revoke microphone access in Android Settings.

### Community

**Community sign-in.** The community opens in your browser. Anyone can browse published projects and read global chat. To publish or send messages, sign in with a separate community account. The community stores your username and a salted password hash, and uses a browser cookie for your session.

**Files and posts.** Selecting files for upload sends their contents and relative paths to the community before publication. Saved drafts are stored on the server. Published projects, files, comments and global chat messages are public and can be copied by others. Check for personal information and credentials before uploading.

Deleting your app account does not automatically delete your community account or posts. For requests about community data, [contact us](https://solnext.app/privacy.html?lang=en#contact) and specify your community username. Never send your password.

## 安卓 v0.3.9 · Build 1128 · 2026 年 12 月 31 日

安卓公开版需要登录 codex go 账号，使用自配模型也要登录。应用账号与 ChatGPT 或其他模型服务账号相互独立。你可以通过 CC Switch 自行配置模型，也可以自愿开通托管对话服务。设备权限和语音设置可分别选择。

### 公开公告

打开首页或登录页时，Android 应用会定期从 dl.solnext.app 获取公开公告。服务器会接收 IP 地址等连接信息，请求中不包含账号、设备标识或 Cookie。应用将公告及关闭记录保存在本机，不向服务器发送这些公告的已读回执。

### 语音与对话

**开始语音对话。** 在普通对话中点「Codex 实时语音」即可开始收音。首次使用时，如果安卓系统提示授权，允许使用麦克风后即开始。默认情况下，只要没有单独指定语音模型，应用就会优先使用可用的 DeepSeek 语音服务。自配文字模型也适用。

**录音与朗读文字。** codex go 语音服务会核验应用登录状态，将麦克风录音片段转发给 DeepSeek 进行转写，并将待朗读的文字转发给 DeepSeek 合成语音。为执行用量限制，语音服务使用由账号生成的化名标识，记录每分钟请求次数、每日录音时长和朗读文本用量。

**当前对话。** 识别出的消息会自动发送到当前对话。你选择的聊天模型会收到转写文字，按原有服务条款生成回复。对共享画面提问时，远程模型还可能收到屏幕截图。

**其他语音服务。** 如果单独选择语音模型，相应服务商可能会收到用于转写的录音或待朗读的文字。实际处理方式取决于设置、设备支持和服务可用性。即使手机在本机完成语音处理，转写文字仍可能发给远程聊天模型。

**悬浮窗语音。** 输入框为空时，语音可在共享屏幕期间发送问题，或在接管期间发送补充指令。其他情况下，听写结果先填入输入框供你核对。即使尚未确认发送文字，听写录音也可能已经发给语音服务进行转写，包括由 codex go 转发给 DeepSeek。

**如何控制。** 再点一次语音按钮即可结束。你可以改用文字输入，或在安卓系统设置中撤销麦克风权限。

### 社区

**社区登录。** 社区在浏览器中打开。任何人都可以浏览已发布的项目、阅读全球聊天室消息。发布作品或发送消息需要单独登录社区账号。社区保存用户名和加盐后的密码哈希，并使用浏览器 Cookie 维持登录。

**文件与发言。** 选取文件上传时，文件内容和相对路径会在发布前发到社区。保存的草稿存放在社区服务器上。已发布的项目、文件、评论和全球聊天室消息对外公开，其他人可以复制。上传前请检查有无个人信息或密钥。

注销应用账号不会自动删除社区账号或已发布的内容。如需处理社区数据，请[联系我们](https://solnext.app/privacy.html?lang=zh#contact)并注明社区用户名，切勿提供密码。

---

<details>
<summary>Archived policy for earlier releases through Build 1043</summary>


**Effective Date:** December 4, 2026  
**Last Updated:** December 13, 2026<br>
**Application:** Sol Next (`ai.sol.next`)  
**Version Covered:** v0.3.3 (Build 1014) and subsequent releases, including v0.3.7 (Build 1043)
**Developer / Data Controller:** codex go  
**Contact Email:** [chongyangzhang92@gmail.com](mailto:chongyangzhang92@gmail.com)  
**Public Privacy Policy URL:** https://solnext.app/privacy.html

---

## 1. Plain-Language Summary

Sol Next is built **local-first**. Your virtual displays, app logins, personal memory, local documents, audio library, offline maps, and 54+ built-in utilities stay on your physical Android device.

- **No account required:** You can install and use Sol Next without creating an account.
- **Hardware-encrypted BYOK API keys:** Any model API keys you enter are encrypted on your handset using Android Keystore and are **never uploaded** to Sol Next servers.
- **Zero ads, zero trackers, zero IP logging:** Sol Next contains no third-party advertising SDKs, no behavioral analytics trackers, and **does not log your IP address**. We record only **anonymized 2-letter ISO region counters** (e.g., `US`, `JP`, `DE`, `CN`) with no user or device identifier to monitor regional download mirror health.
- **Opt-in Accessibility Service:** Strictly user-initiated to perform cross-app actions you request. Zero silent background data collection, zero credential harvesting, and built-in **36-language Payment-Only Guard** plus automatic CAPTCHA handoff.
- **Instant Account Deletion:** If you create an optional account, you can permanently delete it and all associated server-side records at any time in-app or via `DELETE /v1/auth/account`.

---

## 2. Information Processed On-Device (Never Sent to Sol Next)

The following data stays exclusively in private storage on your Android device unless you explicitly choose to share or export it:

1. **BYOK Model API Keys & Endpoints:** Stored strictly on-device in hardware-backed encrypted storage (`Android Keystore`). When you run an AI prompt, your device connects directly to the model provider endpoint you configured (for example, an OpenAI-compatible, Anthropic, Gemini, DeepSeek, or private LAN server). Sol Next servers never receive or store your BYOK API keys.
2. **Virtual Phone Sessions & Installed App Logins:** Background virtual displays run locally on your physical handset. Your sign-ins, cookies, and screen states inside third-party apps stay on your phone.
3. **Personal Memory, Chat History & Local Knowledge Base:** Preferences, task history, locally distilled skill improvements, and imported documents remain on your device.
4. **Offline Suite Data:** Local DOCX/XLSX/PPTX/PDF files, Hi-Res audio playlists, offline maps, QR scans, Mini-App Studio projects, and 54+ offline tool inputs run locally with zero network transfer.
5. **Encrypted Desktop Bridge (`sol-bridge`):** Pairing between Sol Next and your macOS or Linux computer uses end-to-end encrypted `solbridge://v2` sessions controlled solely by your paired devices.

---

## 3. Minimal Network & Optional Service Data

### 3.1 Zero IP Logging & Anonymized 2-Letter Region Counters
When checking for app updates, fetching open plugin catalogs, or downloading verified release assets from official mirrors:
- **Zero IP address logging:** Sol Next update and mirror endpoints do not retain client IP addresses in application logs or analytics tables.
- **Anonymized 2-letter region counters:** Edge routing may increment an aggregate, non-personal 2-letter ISO 3166-1 alpha-2 country/region counter (such as `US`, `DE`, `JP`, `KR`, `CN`) solely to measure mirror capacity and regional uptime. These counters contain no IP addresses, no device IDs, no cookies, and cannot be linked back to any individual.

### 3.2 User-Configured Model Providers (BYOK / Third-Party APIs)
When you explicitly run an AI task using a remote third-party API provider you configured, the task prompt and any screen context strictly necessary to fulfill that step are transmitted directly from your device over TLS/HTTPS to the provider you chose, governed by that provider's privacy policy. You may switch providers at any time or use offline tools / a private local model server.

### 3.3 Optional Account Services
Creating an account is completely optional. If you choose to sign in for optional starter credit or cloud relay features, only the minimum account identifier (such as your chosen email or sign-in token) and usage balance ledger needed to provide that service are processed, protected with TLS in transit and encryption at rest.

---

## 4. Optional Android Accessibility Service Disclosure

Sol Next offers an optional **Android Accessibility Service** to help users automate multi-step tasks across apps hands-free and assist users with repetitive mobile workflows.

- **Strictly User-Initiated:** The Accessibility Service is **off by default**. It activates only after you explicitly review our prominent in-app disclosure, enable it in Android System Settings, and submit a specific command or task.
- **Exact Scope of Use:** Used solely to inspect active UI elements on the virtual or foreground screen during an active user-initiated task and perform requested taps, swipes, or text entry on your behalf.
- **Zero Silent Collection:** Sol Next **never** silently monitors your phone in the background, never harvests passwords, banking credentials, or private messages, never sells UI content, and never uses the Accessibility API to change device settings without your permission or prevent uninstallation.
- **36-Language Payment-Only Guard & Safety Locks:**
  - Before any real payment, money transfer, or final checkout confirmation across 36 supported languages, Sol Next automatically pauses and requires your explicit manual confirmation.
  - Whenever a CAPTCHA or human-verification challenge appears, Sol Next pauses and returns direct control to you.
  - During game co-driving, the automatic in-game recharge lock blocks top-up screens from accidental taps.
- **Revoke Anytime:** You can disable the Accessibility Service immediately via Android Settings → Accessibility → Sol Next, or toggle individual task permissions inside Sol Next.

---

## 5. Other Optional Android Permissions

Every permission in Sol Next is requested just-in-time for the specific feature you choose to enable:

| Permission | Purpose | Optional? |
| :--- | :--- | :--- |
| **Display Over Other Apps (Overlay)** | Floating interactive picture-in-picture (PiP) preview, multi-screen quick switcher, and optional 3D roaming companion | Yes |
| **Microphone (`RECORD_AUDIO`)** | Live Voice co-driving, offline speech recognition, and voice commands | Yes |
| **Phone / Call Screening** | Optional AI call answering and call summary where permitted by local law | Yes |
| **Read calendar (READ_CALENDAR)** | Optional matching of receipt dates to calendar events after confirmation, and calendar queries through the assistant. Read-only. You can instead select an ICS file for receipt review. | Yes |
| **Notifications (`POST_NOTIFICATIONS`)** | Live task progress notifications and payment confirmation prompts | Yes |
| **Bluetooth / Nearby Devices / NFC** | USB/Bluetooth Hi-Res audio routing, automatic car-link detection, and Bump-to-Friend pairing | Yes |
| **Local Files / Media** | Opening and saving local Office documents (DOCX/XLSX/PPTX/PDF), audio, and video | Yes |

---

## 6. Data Retention & Account Deletion

- **On-Device Data:** You control 100% of local data. Clearing app storage, deleting items in-app, or uninstalling Sol Next permanently removes all local chats, keys, memories, and cached files.
- **Server-Side Account Deletion (`DELETE /v1/auth/account`):** If you created an optional cloud account, you may permanently delete your account and all associated server-side data at any time via:
  1. **In-App:** Open Sol Next → **Settings → Account → Delete Account** (triggers an authenticated `DELETE /v1/auth/account` request).
  2. **Authenticated API Call:** Send an authenticated `DELETE /v1/auth/account` request using your active account bearer token to immediately purge your account profile, auth sessions, and credit ledger.
  3. **Email Request:** Email [chongyangzhang92@gmail.com](mailto:chongyangzhang92@gmail.com) with the subject `Account Deletion Request — Sol Next` from your registered address.

Account deletion via `DELETE /v1/auth/account` is executed immediately upon verification (and within 30 days maximum for any manual email request). No personal identifiers are retained after deletion except where strictly required by mandatory law.

---

## 7. Global Privacy Rights (GDPR, UK GDPR, APPI, CCPA/CPRA, PIPL)

Regardless of where you live — including the **European Economic Area (EEA)**, **United Kingdom**, **Japan (APPI)**, **South Korea (PIPA)**, **United States (California CCPA/CPRA)**, or **Mainland China (PIPL)** — we respect your data rights:

- **Right of Access & Portability:** Inspect or export your local data directly on-device, or request confirmation of any optional account record.
- **Right to Rectification & Erasure:** Correct or permanently delete your local data anytime, or erase any optional server account via `DELETE /v1/auth/account`.
- **Right to Withdraw Consent & Object:** Disable any optional permission (including Accessibility, Microphone, Overlay, or Phone) in Android Settings at any time without losing core offline functionality.
- **No Sale or Sharing of Personal Information:** We **do not sell** personal data and **do not share** personal data for cross-context behavioral advertising.
- **Lawful Basis (GDPR Art. 6):** Processing of optional services relies on your explicit consent (Art. 6(1)(a)) or performance of the service you requested (Art. 6(1)(b)).

---

## 8. Children's Privacy & Public-Welfare Compute Grants

Sol Next does not knowingly collect personal data from children under 13 (or the applicable age of digital consent in your jurisdiction, such as 16 in certain EEA member states) without verifiable parental or guardian consent.  
For our global public-welfare compute grant program supporting underprivileged children under 16, teachers, and students worldwide, applications submitted by a parent, guardian, or teacher to `chongyangzhang92@gmail.com` are used solely to review and provision the grant and are never shared or used for marketing.

---

## 9. Security Measures

- Hardware-backed Android Keystore encryption for BYOK API keys and local secrets.
- TLS 1.2+ / HTTPS for all remote network connections and `solbridge://v2` end-to-end encryption for desktop bridge sessions.
- Signed release APKs (Android APK Signature Scheme v2/v3/v3.1 rotated signing certificate `solnova`, SHA-256 `0537c3cdb0bc1b41eb0e32dc047dac8d1e50531eef0d6e0a164c739f701e19a4`) with publicly verifiable SHA-256 checksums.
- Open-source code under Apache-2.0, available for independent audits.

---

## 10. Policy Changes & Contact

If we make material updates to this Privacy Policy, we will update the "Last Updated" date at the top of this page and publish the updated policy at `https://solnext.app/privacy.html`.

For privacy questions, security reports, GDPR/APPI/CCPA requests, or deletion assistance, contact:

- **Developer:** codex go
- **Email:** [chongyangzhang92@gmail.com](mailto:chongyangzhang92@gmail.com)
- **Repository:** https://github.com/chongyangzhang92-hub/codex-go


### Optional tools in 0.3.6

If you enable inbox duty, Sol checks supported notification replies for the selected conversation. Rules, drafts and activity records are stored in the app. Generating a model draft sends the redacted message to the configured provider after confirmation. Template auto-replies are off by default and time limited.

Codex native sessions use a separate account workspace. Provider requests, sign-ins, optional plugin downloads and tool calls contact their respective services. Read the permissions and policies of each service before using it. Depending on the task and current model capabilities, requests may include screenshots or extracted screen text. Supplemental interface translation uses on-device translation models, which may require a model download. App language changes do not translate stored user documents or messages.


### Receipt and calendar review

Receipt extraction and date comparison run on the device. If you grant calendar access, other calendar queries you initiate through Sol Next can also read event titles, times and locations. You can revoke this permission in Android Settings. Calendar details returned to a task may be included in requests to its configured model service. Selecting an ICS file for local matching does not require calendar permission.

Imported files and saved reports may contain personal information, including OCR text and event names. These files are stored in the app's local file area. Review them before sharing. On a shared installation, changing accounts does not isolate this file area.

## Android 0.3.6 additions

Circle search starts locally. After confirmation, supported models may receive a selected crop and derived context. Web lookup may transmit extracted search terms. Do not include confidential material. Screen access and protected content are subject to Android restrictions. Clipboard processing requires user interaction in the foreground. Files imported from a granted directory become copies in the shared on-device Results area. Removing a folder grant does not remove imported copies.

The usage panel keeps counters in memory per task. Provider totals and cache figures depend on published usage fields. Reductions compare supported text segments with local tokenization. Counters do not replace a provider invoice. Optional remote models may also be used for writing, image generation or translation. Offline language packs may require a separate download. Call audio and transcription depend on the device, permissions and user settings. Only record with the appropriate consent.

Sol Next Mirror is a separate source distribution. It requires an authorized debugging connection. Screen observation, clipboard sharing and recording have privacy implications. Disconnect untrusted devices, close mirrors when done and protect local captures.

## Android 0.3.7

After permission setup, Sol can check injected gestures on its own touch pad and a temporary virtual display. It stores local calibration results by account, input type and display configuration. You can skip the check or reset a profile in Touch accuracy check. Finger calibration requires your own samples.

Sol can reuse locally verified app entry points and retrieve past task reports for your account. Reports may contain information from your original task. Review the contents before sharing. When intent needs clarification, your configured model provider may receive the request and relevant task context to determine how to handle it.

Opening an online plugin source contacts its host. Calling an installed network tool may send arguments to the endpoint you selected. Review permissions and destinations before installing a tool. When you confirm a handoff, the selected Android app receives the shared text and handles it under its own privacy policy.

</details>
