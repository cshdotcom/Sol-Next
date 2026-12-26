# Global Distribution & App Store Submission Guide — codex go

Distribution notes for **codex go (`ai.sol.next`)** across **Google Play**, **Samsung Galaxy Store**, **Huawei AppGallery**, **CoolApk (酷安)**, **IzzyOnDroid / F-Droid**, and **Obtainium**.

---

## 1. Android APK downloads · v0.3.8 (Build 1104)

[Fast ARM64 download](https://dl.solnext.app/fast/) · [SHA-256 checksums](https://dl.solnext.app/SHA256SUMS.txt) · [Release notes](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1104)

Use **codex go** as the display name in every language. The maintainer distributes this app independently of OpenAI. The Build 1104 tag includes the Android, iOS and HarmonyOS client source. Some runtime assets are distributed separately. The ARM64 APK includes separately licensed components and requires sign-in.

The store examples below concern earlier builds. Review the actual distribution channel and [current privacy notice](https://solnext.app/privacy.html) before preparing a new submission.

| Field | Release Value |
| :--- | :--- |
| **Application ID** | `ai.sol.next` |
| **ARM64 Version Name / Code** | `0.3.8` / `1104` |
| **Min / Target SDK** | `minSdk 29` (Android 10–16+) / `targetSdk 36` · 16 KB native page-size ready |
| **Signing Certificate (`solnova`, v3/v3.1 rotated) SHA-256** | `0537c3cdb0bc1b41eb0e32dc047dac8d1e50531eef0d6e0a164c739f701e19a4` |
| **ARM64 APK** | [codex go · ARM64 1104](https://dl.solnext.app/v0.3.8/Sol-Next-v0.3.8-build.1104-arm64.apk) · 573.6 MiB · [GitHub](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1104/Sol-Next-v0.3.8-build.1104-arm64.apk)<br>SHA-256 `d1caa5eacd3c45da5064579319ee880f82dfa4ec399b37e02ae5ba29ab3a8276` |
| **Universal APK · legacy Build 1059** | [Universal 1059](https://dl.solnext.app/v0.3.8-build.1059/Sol-Next-v0.3.8-build.1059-universal.apk) · 779.7 MiB · Manual updates only<br>SHA-256 `7509a4567662a25f058bf5f80a72295fbb98cb792aa29a550bf79e202ffbd773` |
| **Desktop Bridge (`darwin-arm64`)** | `sol-bridge-darwin-arm64`<br>SHA-256: `059650388b85a24e2e7d31f97f13b47a35fa238a88044b6c6d27ad43dd3bacb3` |
| **Desktop Bridge (`linux-x86_64`)** | `sol-bridge-linux-x86_64`<br>SHA-256: `00de08a706e9ce1e20666b14cc1273fecd5262c39c907f35a14454d8e04ad824` |
| **Public Privacy Policy URL** | `https://solnext.app/privacy.html` |
| **Account Deletion URL** | `https://solnext.app/privacy.html#account-deletion` (`DELETE /v1/auth/account`) |
| **Obtainium Config URL (ARM64)** | `https://solnext.app/obtainium/codex-go.json` |
| **Fastlane Metadata Locales (8)** | `en-US`, `zh-CN`, `ja-JP`, `ko-KR`, `ar`, `es-ES`, `de-DE`, `fr-FR` (`fastlane/metadata/android/`) |

---

## 2. Google Play Console Submission Playbook

### 2.1 Historical AccessibilityService API example

Navigate to **Play Console → Policy and programmes → App content → Sensitive permissions and APIs → Accessibility API**.

1. **Does your app use the AccessibilityService API?**
   - **Yes**
2. **Is your app an accessibility tool? (`isAccessibilityTool`)**
   - Select **No** (unless explicitly submitting as a dedicated disability-assistance build; codex go is a general-purpose user-initiated productivity automation assistant that provides hands-free and repetitive-task relief).
3. **Core Functionality & Purpose (copy-paste verbatim):**
   > codex go is an on-device mobile productivity assistant that lets users automate multi-step cross-app errands by voice or text (for example: extracting an address from a chat and opening navigation, comparing prices across shopping apps, or completing repetitive multi-screen tasks hands-free) inside user-visible virtual screens while keeping the main display free.
   >
   > The AccessibilityService API is strictly optional (disabled by default) and is used solely when the user explicitly initiates a task, to read the active UI hierarchy on the target screen and dispatch user-requested taps, swipes, and text input. codex go performs zero silent background monitoring, never collects or sells screen contents or credentials, never alters system settings without consent, and never blocks uninstallation.
   >
   > Safety safeguards built into every task:
   > 1. A 36-language Payment-Only Guard automatically pauses before any real payment, money transfer, or final checkout so the user must manually confirm.
   > 2. Any CAPTCHA or human verification immediately pauses execution and returns direct touch control to the user.
   > 3. Users can pause, take over by touch, or disable the Accessibility Service at any time via Android Settings.
4. **Prominent In-App Disclosure Checklist (required before system prompt):**
   - Show a full-screen/modal disclosure dialog *before* opening `Settings.ACTION_ACCESSIBILITY_SETTINGS` explaining clearly: (a) what data is read on screen during an active user task, (b) why it is required, (c) that zero data is silently collected or uploaded to codex go servers, and (d) explicit **Agree / Decline** buttons.
5. **Unlisted YouTube Reviewer Video Checklist (30–60 seconds):**
   - Clip 1 (0:00–0:15): Fresh launch showing Accessibility is OFF by default and the prominent in-app disclosure modal with Agree/Decline.
   - Clip 2 (0:15–0:30): User taps Agree → enables codex go in Android Accessibility Settings.
   - Clip 3 (0:30–0:50): User gives a benign multi-step task (e.g., look up an item or open Maps) showing visible execution, manual takeover, and instant pause/stop button.
   - Clip 4 (0:50–1:00): Show Payment-Only Guard stopping cleanly before checkout.

---

### 2.2 Earlier Data Safety example through Build 1043

Navigate to **Play Console → App content → Data safety**:

| Question | Answer | Notes |
| :--- | :--- | :--- |
| **Does your app collect or share any of the required user data types?** | **Yes** *(only if optional cloud account/trial credits are enabled)* OR **No** *(if Play flavor is purely BYOK + offline)* | Recommended for Play release with optional account sign-in: **Yes (Collected: Optional Account Email/ID only; Shared: No)**. |
| **Is all of the user data collected by your app encrypted in transit?** | **Yes** | All network requests enforce HTTPS/TLS 1.2+; `sol-bridge` uses `solbridge://v2` E2EE. |
| **Do you provide a way for users to request that their data is deleted?** | **Yes** | In-app Settings → Account → Delete Account (`DELETE /v1/auth/account`) + Web Deletion URL: `https://solnext.app/privacy.html#account-deletion`. |
| **Can users use the app without creating an account?** | **Yes** | Install & run directly with BYOK or 54+ offline tools. |
| **Independent Security Review** | **No** *(unless MASA audited)* | Apache-2.0 open-source codebase open for public audit. |

#### Data Types Breakdown (Optional Cloud Account Flavor)
- **Personal info → Email address / User IDs:** Collected = **Yes (Optional)**, Shared = **No**, Ephemeral = **No**, Required = **No (user can opt out / use without account)**, Purpose = **Account management**.
- **Location:** Collected = **No**, Shared = **No** *(offline maps stay on-device; region health uses only anonymized 2-letter aggregate counters with zero IP logging)*.
- **Financial info:** Collected = **No**, Shared = **No** *(Payment-Only Guard blocks automated payment submission)*.
- **Health & fitness:** Collected = **No**, Shared = **No**.
- **Messages / Emails / SMS:** Collected = **No**, Shared = **No**.
- **Photos & videos / Audio files:** Collected = **No**, Shared = **No** *(processed locally on-device)*.
- **Files & docs:** Collected = **No**, Shared = **No** *(local Office editor stays on-device)*.
- **App activity / App info & performance / Device or other IDs:** Collected = **No**, Shared = **No** *(zero behavioral analytics SDKs, zero ad IDs, zero IP logs)*.

> **Important BYOK Note:** User-supplied API keys stored in Android Keystore and sent directly from the user's device to a third-party LLM provider selected by the user are user-directed transfers, not data collected by the developer. Clearly link `https://solnext.app/privacy.html` in the Play listing.

---

### 2.3 Automated Fastlane Supply Upload (Build 1043 example, all 8 locales)

Metadata for 8 store locales lives in `fastlane/metadata/android/{en-US,zh-CN,ja-JP,ko-KR,ar,es-ES,de-DE,fr-FR}/` with store character caps (`title <= 30`, `short_description <= 80`, `full_description <= 4000`, release notes <= 500). Each locale includes release notes in `changelogs/1043.txt`.

```bash
# Dry-run validate metadata & upload to internal testing track
fastlane supply \
  --package_name ai.sol.next \
  --metadata_path fastlane/metadata/android \
  --track internal \
  --version_code 1043 \
  --skip_upload_images true \
  --skip_upload_screenshots true \
  --aab app/build/outputs/bundle/release/app-release.aab
```

> **Google Play 16 KB & Target SDK Checklist:**
> - `targetSdk = 36` (meets 2026 Play requirement).
> - Native `.so` libraries aligned for 16 KB Android page size.
> - Upload an `.aab` signed with the Play App Signing upload key (keep your `solnova` direct-distribution key backed up separately if enrolling in Play App Signing).

---

## 3. Samsung Galaxy Store Submission Checklist

- [ ] **Developer Portal:** Register at [Samsung Galaxy Store Seller Portal](https://seller.samsungapps.com/) (`ai.sol.next`).
- [ ] **Binary:** Upload `Sol-Next-v0.3.8-build.1104-arm64.apk` signed with the rotated `solnova` certificate (`0537c3cdb0bc1b41eb0e32dc047dac8d1e50531eef0d6e0a164c739f701e19a4`) — Galaxy Store supports direct APK upload with your own signing key (preserving seamless upgrades with GitHub/Obtainium users!).
- [ ] **Device Compatibility:** Target Android 10–16+ (`minSdk 29`), highlight Galaxy 120Hz/144Hz adaptive display & DeX / multi-window compatibility.
- [ ] **Metadata:** Reuse `fastlane/metadata/android/` copy for English (`en-US`), Korean (`ko-KR`), Japanese (`ja-JP`), Simplified Chinese (`zh-CN`), Arabic (`ar`), Spanish (`es-ES`), French (`fr-FR`), and German (`de-DE`).
- [ ] **Review Notes for Samsung Testers:**
  - Explain that sign-in is required. Provide a separate review account through the store’s private review channel. Reviewers can select the optional model service or their own provider.
  - Explain the optional Accessibility Service & Overlay permissions, plus the 36-language Payment-Only Guard and automatic CAPTCHA handoff.
- [ ] **Privacy Policy URL:** `https://solnext.app/privacy.html`.

---

## 4. Huawei AppGallery Submission Checklist

- [ ] **Platform Compatibility Note:** Explicitly mark **Android 10–16+ (EMUI / Android-compatible devices)** and clearly state in the description and review notes that **HarmonyOS NEXT (non-Android kernel) is not supported**.
- [ ] **HMS Independence:** codex go does not depend on Google Mobile Services (GMS) or proprietary cloud push to function — offline utilities, BYOK APIs, virtual screens, and car-link work cleanly on HMS Android handsets.
- [ ] **China Mainland Compliance (if publishing to CN AppGallery):**
  - Complete MIIT Mobile App ICP Filing (`APP 备案`) for package `ai.sol.next` and certificate SHA-256 `0537c3cdb0bc1b41eb0e32dc047dac8d1e50531eef0d6e0a164c739f701e19a4`.
  - Ensure first-launch Privacy Policy popup appears before any network request or sensitive permission request (with explicit Agree / Disagree & Exit options).
  - Verify `PRIVACY_POLICY.md` / `https://solnext.app/privacy.html?lang=zh` includes developer contact and `DELETE /v1/auth/account` deletion flow.
- [ ] **Global AppGallery (Non-CN regions):** Upload `Sol-Next-v0.3.8-build.1104-arm64.apk`, paste localized descriptions from `fastlane/metadata/android/`, and include the Accessibility reviewer walkthrough video.

---

## 5. CoolApk (酷安) Distribution Checklist

CoolApk is a premier channel for Android power users in Mainland China.

- [ ] **Developer Verification:** Verify developer account on CoolApk Developer Center for `ai.sol.next` (matching signing cert SHA-256 `0537c3cdb0bc1b41eb0e32dc047dac8d1e50531eef0d6e0a164c739f701e19a4`).
- [ ] **Upload Package:** Use `Sol-Next-v0.3.8-build.1104-arm64.apk` as the primary package. Share these official links in the release post.
  - ARM64 (573.6 MiB) · `https://dl.solnext.app/fast/`
  - ARM64 direct · `https://dl.solnext.app/v0.3.8/Sol-Next-v0.3.8-build.1104-arm64.apk`
  - Universal (legacy Build 1059, 779.7 MiB, manual updates only) · `https://dl.solnext.app/v0.3.8-build.1059/Sol-Next-v0.3.8-build.1059-universal.apk`
- [ ] **Metadata & Changelog:** Paste `fastlane/metadata/android/zh-CN/short_description.txt`, `full_description.txt`, and the release notes for the uploaded build.
- [ ] **Community Release Post Essentials:**
  - Describe multi-step task completeness, independent work during replies, interruption recovery, daily briefings, preferences, game input and multiple virtual screens.
  - Use the [official SHA-256 checksums](https://dl.solnext.app/SHA256SUMS.txt) and Privacy Policy link (`https://solnext.app/privacy.html?lang=zh`).

---

## 6. IzzyOnDroid, F-Droid & Obtainium Checklist

### 6.1 Obtainium

Choose one ARM64 Obtainium profile, [official website](https://solnext.app/obtainium/codex-go-direct-arm64.json) or [GitHub](https://solnext.app/obtainium/codex-go.json). For Universal, use the manual download in section 1.

Official Android tags use `vX.Y.Z-build.N`. Retain the monotonic Android build suffix on future releases. Verify that both profiles extract N from the latest tag, accept an installed numeric version code, and select exactly one APK. In the OTA manifest keep `version_code` equal to `versionCode`, and keep each asset’s bare `sha256` consistent with its `digest`. Installers must still validate package identity and Android signing continuity.

### 6.2 IzzyOnDroid Fast-Track Submission
IzzyOnDroid automatically ingests `fastlane/metadata/android/` from your GitHub repository and distributes your official signed GitHub Release APKs!
- [ ] Only `Sol-Next-v0.3.8-build.1104-arm64.apk` is available as an APK on GitHub Release `v0.3.8-build.1104`. Check license eligibility before submission.
- [ ] Confirm `fastlane/metadata/android/en-US/` and localized folders are pushed to `main` (IzzyOnDroid pulls `title.txt`, `short_description.txt`, `full_description.txt`, and the changelog for the submitted build).
- [ ] Open a submission issue in `IzzyOnDroid/repo` referencing:
  - Package: `ai.sol.next`
  - Repo: `https://github.com/chongyangzhang92-hub/codex-go`
  - Recipe: `fdroid/ai.sol.next.yml`
  - Signing Key SHA-256: `0537c3cdb0bc1b41eb0e32dc047dac8d1e50531eef0d6e0a164c739f701e19a4`
  - **License Note for IzzyOnDroid / F-Droid Main Repo:** F-Droid and IzzyOnDroid strictly require an OSI/FSF-approved FOSS license (such as `Apache-2.0`) on the tagged source release; confirm repository license alignment before submitting an RFP to `fdroiddata` or `IzzyOnDroid`.

### 6.3 F-Droid Reproducible Build Submission (Build 1043 source only, `fdroid/ai.sol.next.yml`)
- [ ] Test local reproducible build with `fdroid build -v -l ai.sol.next` against `fdroid/ai.sol.next.yml`.
- [ ] Verify APK binary reproducibility against the Build 1043 `binary:` URL (`Sol-Next-v0.3.7-build.1043-arm64.apk`) and `AllowedAPKSigningKeys: 0537c3cdb0bc1b41eb0e32dc047dac8d1e50531eef0d6e0a164c739f701e19a4`.
- [ ] Ensure no proprietary closed-source telemetry blobs exist in the Gradle dependency graph (`fdroid scanner ai.sol.next`).
- [ ] Submit Merge Request adding `metadata/ai.sol.next.yml` to `https://gitlab.com/fdroid/fdroiddata`.
