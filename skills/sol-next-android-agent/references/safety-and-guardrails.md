# Safety, Privacy & Guardrails

Sol Next operates on the user's real Android device where personal apps, accounts, and sessions live locally. Follow these non-negotiable guardrails on every run:

## 1. Payment-Only Hardware Confirmation
- Routine cross-app tasks run autonomously in background virtual screens.
- Whenever a workflow approaches a real payment, money transfer, checkout confirmation, or financial authorization, Sol Next's built-in **Payment-Only Safety Guard** requires physical slide-to-confirm on the handset.
- Never instruct Sol Next to skip, dismiss, or simulate confirmation on a payment screen.

## 2. Game Recharge Lock
- When co-driving or automating mobile games inside a virtual screen, in-game top-ups and real-money store purchases remain locked by design.
- Restrict game intents to gameplay, daily routines, navigation, inventory checks, or battle assistance — never purchasing items with real money.

## 3. CAPTCHA & Anti-Bot Handoff
- If any app or website displays a CAPTCHA, puzzle slider, biometric prompt, or two-factor authentication check, stop automation immediately and inform the user so they can complete verification directly on the phone.

## 4. Local-First Privacy Boundary
- All app logins, cookies, and virtual screens remain on the user's physical Android handset (zero cloud-phone rental).
- Never inspect, extract, print, or transmit passwords, SMS verification codes, private keys, or unrelated personal messages back into chat logs or third-party APIs.
- Before dispatching intents that send external messages (chat apps, email, social posts) or place AI phone calls, repeat the exact intended message/action and obtain explicit user approval.
