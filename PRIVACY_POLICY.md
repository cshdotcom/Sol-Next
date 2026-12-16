# codex go privacy notice

[Read the current privacy notice for codex go on Android](https://solnext.app/privacy.html) · [查看当前版本的中文隐私说明](https://solnext.app/privacy.html?lang=zh)

Build 1066 requires sign-in. Choose which device permissions to grant and which model service to use. See the current notice above for details on account data, model requests and manual top-ups.

1066 版需要先登录。你可以按需授予设备权限，并选择自己的模型或应用内模型服务。账号、模型请求及人工核账的数据处理方式见上方当前版本说明。

---

<details>
<summary>Archived policy for earlier releases through Build 1043</summary>


**Effective Date:** December 4, 2026  
**Last Updated:** December 13, 2026<br>
**Application:** Sol Next (`ai.sol.next`)  
**Version Covered:** v0.3.3 (Build 1014) and subsequent releases, including v0.3.7 (Build 1043)
**Developer / Data Controller:** 重阳 (Chongyang)  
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

- **Developer:** 重阳 (Chongyang)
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
