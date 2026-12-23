# Koala Macro Bar

An Android overlay "smart pad" and automation bridge for [Koala Sampler](https://www.koalasampler.com/) that lets a musician hand a song to an AI collaborator by humming, beatboxing, or talking — and get the edited song back in place, without leaving the instrument.

> **Status: work in progress.** Built for one musician's daily use, tested on his phone, evolving quickly. Not a polished consumer release, no support promises. Open PRs and docs show current state honestly, including known rough edges.

## The loop

1. Open a song in Koala. A single floating pad sits over Bank A top-left, styled like a Koala sample pad.
2. Tap it. It syncs, then starts recording. Hum a riff, beatbox a groove, or say "add a gritty industrial bass on sequence 4."
3. Tap again. Audio uploads to Google Drive; the pad shows **MARK WORKING**.
4. The AI collaborator (Mark, a Muse) transcribes speech, pitch/rhythm-analyzes humming, and edits the song **as data** — pads, sequences, synth patches, mixer bus effects are all JSON inside the `.koala` file.
5. The pad glows **READY**. Tap it: sync downloads the updated song, three-way merge preserves edits you made meanwhile, Koala auto-reloads the song. Play.

Real example: humming the "Smoke on the Water" riff into the pad produced a guitar part in the song, rhythm phrasing included; speaking "kick on 1 and 3, snare on 2 and 4" produced that sequence; "add reverb to that bassline" produced native bus reverb.

## Features

- **Smart pad state machine** — one draggable pad (idle / recording / uploading / working / ready / error), long-press menu for everything else. No toolbar clutter over the instrument.
- **Koala Sync** — songs sync between phone and Drive via Android Storage Access Framework grant to Koala's folder. Canonical songs hot-swap in place after instructions upload; foreign songs never overwritten; timestamped backups; per-song status, no silent skips.
- **Current-song handoff + three-way merge** — hand off whatever song is open, keep editing while the AI works; base/yours/mine merge at pad, sequence, and mixer-bus level. Conflicts keep your version, save the AI's as an alternate, and report.
- **Auto-reload** — after sync, accessibility taps drive Koala's LOAD menu so the updated song is playing without manual file handling. DISCARD is only auto-tapped when safe.
- **Explore Mode** — general phone control for the agent: screenshot to Drive, JSON action files back (tap, swipe, long-press, global, batch), STOP kill switch, audit log, safety caps.
- **ASK voice** — speak instructions over Koala without switching apps; raw audio preserves melody that speech-to-text would lose.
- **Email wake ping** — after pad upload, a Gmail ping wakes the agent immediately instead of polling. *(PR open at time of writing)*
- **Explore approval** — request phone control from chat, approve on a card, session starts. *(PR open at time of writing)*
- **Self-update** — manual in-app update from GitHub Releases; CI builds signed debug APK on every merge to main.
- **Calibration mode + macros** — capture tap coordinates, run ordered tap sequences.

## Architecture

```text
Phone (this app, Kotlin, Android 14+, no root)
  Overlay pad ── AccessibilityService (gestures, screenshots)
  Drive sync (SAF grant to Koala songs folder, drive.file scope)
        │  instructions audio + song file
        ▼
Google Drive "Agent Bridge"
        │
        ▼
AI collaborator (Mark / Muse on a VM)
  faster-whisper transcription, pitch/onset analysis
  Koala desktop on VM for load/render verification
  Song generation as data: sampler/sequence/mixer/synth JSON
        │  updated .koala, same filename
        ▼
Pad glows READY ── tap ── merge + hot-swap + auto-reload
```

Key discoveries documented in [docs/procedures/](docs/procedures/): `.koala` file format, Quokka synth parameter map (shape/morph/filter/LFO/envelopes), mixer bus effects (31 types, persist in song), stretch algorithms, arbitrary pad colors beyond the UI palette, song visual organization conventions.

## How this was built

Directed by Tyler Camp, implemented with AI coding agents under human review:

- Tyler: product design (smart pad, INSTRUCTIONS pad, handoff/merge semantics), hands-on testing, merge approval on every PR.
- Mark (Muse): song generation/analysis, procedure mapping, scoped code changes and PRs, driving Explore sessions.
- Neon (Gemini via Antigravity CLI): larger Android features early on; later narrow code-review/fix passes to conserve quota.

Every merge requires Tyler's approval and green CI. AI assistance is disclosed here rather than hidden; the interesting engineering is the workflow design and verification discipline around the agents, not pretending code appeared unaided.

## Tests & CI

- 200+ JVM unit tests (sync planning, merge engine, pad state machine, uploaders, banner policy), run in GitHub Actions on every PR.
- CI builds a signed debug APK and publishes a release on merge to main; phone self-updates manually from Releases.
- Manual verification checklists live in PR descriptions and docs; phone-only behavior (accessibility taps, overlay alignment) is verified on device, not assumed.

## Setup (personal-use checklist)

1. Install APK from GitHub Releases; allow install from this source.
2. Grant: display over other apps, accessibility service (allow restricted settings if sideloaded), battery unrestricted, notifications.
3. Sign in to Google Drive in app; pick/create "Agent Bridge" folder. Scope is `drive.file` (+ optional `drive.readonly` to read agent action files); never full Drive access.
4. Grant Koala songs folder via system picker when prompted (persisted read/write).
5. Optional: authorize `gmail.send` for wake ping; configure recipient.
6. Open Koala, start floating pad, tap, hum.

## Privacy & permissions transparency

- Accessibility service: gestures and screenshots only during Explore/pad flows; STOP always visible/accessible; audit log per session. Window-content retrieval is used only where auto-reload needs UI text; see manifest/config in repo.
- Microphone: only while pad/ASK recording state is active, with visible red recording pad.
- Drive: `drive.file` scope, files this app creates/opens; songs and instruction audio go to your own Drive folder.
- No analytics, no ads, no third-party tracking, no API keys on device. The phone contains no vision/LLM calls; intelligence lives agent-side.
- Explore Mode warning: an external agent sends live taps. Use test projects, keep STOP in reach.

## Roadmap

- Remote Koala Connect (feature requested from Koala's developer) to replace file merge with a live shared session.
- Split Smart Pad (Koala-only, shareable) from Macro Bar (general automation) if other musicians want it.
- Native approval-card connector for Explore requests.
- Demo video + screenshots; README media pass.

## License / reuse

Personal project, work in progress. Code is public for portfolio and learning; ask before redistributing builds. Koala Sampler is a product of Elf Audio; this project is unaffiliated.
