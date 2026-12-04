# Pairing Sol Next with Agensi Voice Models

Sol Next runs tasks autonomously across up to four background Android screens while the user keeps working. On Agensi, you can optionally pair Sol Next with hosted voice tools (such as **ElevenLabs**, **MiniMax**, or **HeyGen** voices) to turn background phone updates into crisp spoken briefings — without requiring users to configure separate voice API keys.

## Recommended Voice Workflows

1. **Hands-Free Task Dispatch & Completion Briefings**
   - After dispatching a background task (e.g., comparing prices across shopping apps, checking commute routes, or summarizing notifications), prepare a concise 2–4 sentence summary of the dispatched status or reported result.
   - Ask the user if they want the briefing read aloud via their preferred Agensi voice tool, confirming per-call approval before invoking a paid voice call.

2. **Multilingual Spoken Summaries (36 Languages)**
   - Sol Next supports **36 native UI and voice languages** (including Chinese, English, Japanese, Korean, Spanish, French, German, Portuguese, Russian, Indonesian, Arabic, Hebrew, Persian, Urdu, Hindi, Thai, Vietnamese, and more).
   - Match the voice briefing language to the user's active conversation language unless they request translation.

3. **Game Session Co-Drive Recaps**
   - When Sol Next finishes a background mobile-game routine (such as daily quests or dungeon sweeps in an enlarged PiP virtual screen), summarize the run cleanly in natural spoken phrasing suitable for short audio playback.

## Voice Script Formatting Tips

- Keep spoken briefings under 60 words for fast playback and low per-call cost.
- Spell out numbers and currencies naturally (e.g., "three minutes faster", "twelve dollars").
- Exclude raw ADB serial numbers, package identifiers, or technical JSON payloads from the spoken text; show those only in the written reply when needed.
- Never include private personal data (phone numbers, addresses, order IDs, verification codes) in audio prompts sent to external voice tools unless the user explicitly asks to include them.
