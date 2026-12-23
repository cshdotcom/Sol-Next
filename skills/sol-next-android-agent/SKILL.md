---
name: sol-next-android-agent
description: Control a real Android 10-17 phone in the background through codex go v0.3.8 across up to four isolated 1080p virtual screens while keeping the phone's main display free. Use when the user asks their desktop AI agent to check connected Android devices, verify a codex go APK checksum, start the background virtual display helper, dispatch cross-app or mobile-game automation tasks to an Android handset, inspect virtual screen status, or generate optional spoken voice briefings of completed phone tasks using Agensi voice tools (ElevenLabs, MiniMax, HeyGen).
---

# codex go — Background Android Agent Skill

Control a physical Android 10–17 handset directly from your AI agent using **codex go v0.3.8** (`ai.sol.next`). Instead of taking over the phone's foreground screen or renting a cloud phone, codex go runs real Android apps and mobile games inside up to **four isolated 1080p hardware-accelerated background virtual screens** while the user keeps full control of their main screen.

## When to Use This Skill

- The user wants to run real Android app workflows (shopping comparisons, message lookups, travel or map checks, document tasks, multi-app routines) from their computer without interrupting their phone screen.
- The user wants to co-drive or automate a mobile game in an enlarged picture-in-picture virtual screen (with landscape/portrait rotation and multi-touch support).
- The user wants to check ADB device readiness, verify an official codex go v0.3.8 APK digest, launch the background virtual display helper, or inspect 1:1 virtual display alignment.
- The user wants a spoken status briefing or voice recap of completed phone tasks using Agensi's integrated voice models (such as ElevenLabs, MiniMax, or HeyGen).

## Prerequisites

1. **Android 10–17 handset** with USB Debugging (or Wireless Debugging) enabled and authorized over `adb`.
2. **codex go v0.3.8 ARM64 Build 1094 (`ai.sol.next`)** installed on the phone from the official release:
   - [Fast ARM64 download](https://dl.solnext.app/fast/) with resume and SHA-256 verification
   - GitHub Releases: `https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1094`
   - Only ARM64 receives OTA updates. For x86_64, use the legacy Universal Build 1059 manual download on the website.
   - Homepage: `https://solnext.app/`
3. A POSIX shell with `adb` available in `PATH` for device commands, plus `shasum` or `sha256sum` for offline APK verification.

## Standard Operating Workflow

Always follow this four-step sequence cleanly and transparently:

### Step 1: Check Device & codex go Readiness
Run the bundled zero-dependency controller script to inspect connected Android devices, confirm `ai.sol.next` is installed, and verify virtual display status:

```bash
sh scripts/sol_next_ctl.sh status
```

If multiple devices are connected, pass `--serial <device_id>`.

- If `adb` is missing, instruct the user to install Android Platform Tools and authorize USB or Wireless Debugging.
- If `ai.sol.next` is not installed, guide the user to download the official `v0.3.8 Build 1094` APK from the official download page or GitHub Releases and verify its SHA-256 digest before installing (see `references/commands-and-mcp.md`). Never pipe remote URLs directly into a shell.

### Step 2: Ensure Background Virtual Display Is Ready
If the user asks for background execution (so their main screen stays completely free) and `virtual_displays` is empty in `status`, verify whether the phone's virtual display helper is active:

```bash
sh scripts/sol_next_ctl.sh verify-vdisplay
```

If no Sol virtual display is active yet and the user approves starting the local helper script on their phone, run:

```bash
sh scripts/sol_next_ctl.sh start-helper
```

### Step 3: Dispatch a Natural-Language Phone Task
Translate the user's goal into a clear, self-contained, single-sentence natural-language instruction (including the target app or game name and the desired stopping point), then dispatch it to codex go:

```bash
sh scripts/sol_next_ctl.sh run --intent "Open Maps, check current transit time to the airport, and summarize the fastest route."
```

You can also open a specific codex go view without running a task:

```bash
sh scripts/sol_next_ctl.sh launch --tab chat
```

Supported tabs: `chat`, `personal_twin`, `brain_cockpit`, `control`.

### Step 4: Optional Voice Briefing (Agensi Voice Models)
If the user asks for a spoken summary or hands-free narration after dispatching or reviewing a phone task, follow `references/voice-narration-workflows.md`:
- Keep the spoken script concise (2–4 natural sentences, matching the user's language — codex go supports 36 languages including RTL).
- Confirm with the user before invoking any paid per-call Agensi voice tool (ElevenLabs, MiniMax, HeyGen) so the user explicitly approves any per-call cost.

## Hard Safety Guardrails (Never Override)

Always enforce every rule in `references/safety-and-guardrails.md`:

1. **Payments & Financial Actions**: Never attempt to bypass codex go's on-device payment-only slide-to-confirm guard. Real payments, transfers, checkouts, and bank authorizations MUST remain confirmed physically by the user on the handset.
2. **Game Top-Ups Blocked**: Never instruct codex go to purchase in-game currency or bypass the built-in recharge lock.
3. **CAPTCHAs & Human Verification**: Never attempt to automate or bypass CAPTCHAs, slider verifications, or anti-bot checks; always pause and let the user complete them on the phone.
4. **No Credential Harvesting**: Never ask for, read, log, or transmit the user's passwords, OTP codes, session cookies, API keys, or local `.env` secrets.
5. **Explicit User Consent**: Always state the exact task intent before dispatching sensitive actions (sending messages to real contacts, posting publicly, modifying system settings, or placing phone calls).

## Reference Files

- `references/commands-and-mcp.md` — Full `sol_next_ctl.sh` CLI usage, official `v0.3.8 Build 1094` SHA-256 digests, and native `sol-mcp` integration reference.
- `references/safety-and-guardrails.md` — Payment-only confirmation rules, CAPTCHA handoff policy, and privacy boundaries.
- `references/voice-narration-workflows.md` — Best practices for pairing codex go background phone runs with Agensi voice tools (ElevenLabs, MiniMax, HeyGen).

## Dot (Cloud-Computer Proactive Companion)

codex go also ships **Dot** — a full recreation of the ChatGPT Dot / Muse proactive companion experience running on a cloud computer (async remote task execution, goal tracking, scheduled check-ins, and BYOK model switching such as `deepseek-flash`, OpenAI, Claude, or Gemini; independently built and unaffiliated with OpenAI).

## Built-in Full Self-Compiling Source (`codex-go-source`)

The latest codex go APK embeds the complete self-compiling source bundle (`codex-go-source`), automatically synced on install or upgrade to the local workspace and `/sdcard/CodexGo/`, together with `scripts/self-build-on-device.sh` (`--status`, `--test-web`, `--rehydrate-assets`, `--bootstrap-sdk`, `--build-apk`).

- The on-device Codex CLI agent can directly inspect its own codebase, patch Kotlin/Rust/web code, recompile an installable preview APK on the phone, and verify performance regressions on the exact same device.
- Real-device proof: diagnosed 60/120Hz touch frame-rate drop, patched Kotlin source & window attributes, compiled and installed a preview build on-device, and measured 578 scroll frames with 0 Missed Vsync, p50 8ms / p90 9ms / p95 10ms / p99 12ms locked at 120Hz.
- Live real-device screenshot: https://solnext.app/media/v038/codex-go-self-compile-120hz.jpg

- **Official X User Group (Global / 加入官方 X 用户交流群)**: https://x.com/i/chat/group_join/g2134654169860718706/D3pmacEv3l (Creator: https://x.com/sqr5u4)
