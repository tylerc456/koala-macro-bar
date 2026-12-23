# Drive to Cloudflare relay migration scan (Dec 23, 2026)

Relay live: https://koala-relay.tylerc456.workers.dev (Worker + Durable Object,
SQLite chunks, 20MB cap, PHONE_TOKEN write/result-read, MARK_TOKEN full).
Verified: health 0.35s, 1.5MB upload 1.6s, poll 0.45s, unauth 401, phone list 403.
PR #39 RelayUploader: toggle default OFF, relay-first pad bundle, Drive fallback,
result poll 5s, READY still Drive sync/merge/reload. Mark listener not built yet.

Principle: relay = fast transport/wake, Drive = archive/fallback/human-visible.
Migrate one touchpoint at a time, dual-write, compare, then flip default.
Never migrate merge/reload logic itself, only transport feeding it.

## Touchpoint map

| # | Touchpoint | Current Drive mechanism | Relay equivalent | Fallback | Order | Risks | Tests |
|---|---|---|---|---|---|---|---|
|1|Pad upload (audio+meta+handoff song)|instructions-inbox folder, 3 files, watcher 1m|POST /bundles zip, x-meta, WS push to Mark|Drive upload (PR39)|1 done code|token entry, bundle size, duplicate processing|relay success skips Drive, failure falls back, dedupe id|
|2|Watcher wake|1m cron poll Drive + watermark/lock|Mark listener WS /ws, wake file/hook, cron backstop 5m|1m cron unchanged|2|listener service recovery, WS reconnect, missed bundle|kill listener, bundle still processed by cron; restart catch-up since=|
|3|Result / READY poll|phone polls Drive song mtime/status, READY glow|GET /bundles/:id/result 5s (PR39), later WS phone|Drive poll|3|result before Drive publish race, stale READY|404 working, result ready, merge still base/yours/mine|
|4|Song publish back|Mark updates Drive file in place, trash dupes, phone sync downloads|POST result bundle with .koala, phone downloads relay, Drive publish parallel archive|Drive sync|4|large song chunking, partial download, merge base mismatch|byte-identical, backup, conflict alternate, auto-reload|
|5|Current-song handoff|song file in inbox bundle, publish_back_as metadata|same metadata in relay bundle x-meta|Drive bundle|1 with pad|most-recent-song mispick unchanged|foreign song, save-before-tap caveat|
|6|Layout cleanup|metadata-only bundle instruction_type, watcher script|same bundle type via relay, preview report in result|Drive metadata|5|ambiguous classification unchanged|scrambled song, icons idempotent, notes preserved|
|7|Email wake ping|Gmail send mark88, 403/API enable, minutes latency|relay WS is wake, ping redundant when relay on|keep ping when relay off|3|double wake dedupe|relay on: no ping; off: ping works|
|8|Explore sessions|screenshot step-NNN.jpg upload, action JSON poll ~10s, session folder|WS bidirectional: phone screenshot POST, Mark action push, step ack|Drive session folder|6 last, highest risk|ordering, screenshot size, STOP latency, audit log, invalid JSON ends session|correct global_action/x1y1, non-empty screenshot verify, STOP immediate, timeout|
|9|Explore approval|approval JSON file in explore folder, phone polls, nonce/expiry|POST /approval relay, phone WS/poll 2s, same nonce/expiry|Drive approval file|6 with Explore|replay, expiry, task binding|expired rejected, nonce reuse rejected, approve card flow|
|10|ASK voice|audio upload Drive, Muse mic foreground|bundle type ask via relay, transcript/result back|Drive/ASK current|7|mic foreground requirement unchanged|hum preserved, no app switch regression|
|11|Koala Sync (library)|Drive Agent Bridge root list/download, SAF songs folder, hot-swap rules|relay song list endpoint + download, Drive archive mirror|Drive sync|8|foreign overwrite rules, duplicates, MD5 verify|never overwrite foreign, canonical replace, status reasons|
|12|Agent Bridge Gemini folders|to-gemini/to-mark/done Drive folders, Gemini reads Drive|no relay equivalent, Gemini has no relay access|keep Drive permanently|never|breaking Gemini bridge|folder-action test unchanged|
|13|Auth scopes|drive.file + drive.readonly + gmail.send, Cloud project API enablement|bearer tokens PHONE/MARK, Keystore encrypted phone, secrets Worker|Google auth for fallback/archive|gradual|token leak in screenshots/logs, rotation, expiry Mar 23 2027 CF token|unauth 401, phone list 403, token never prefilled/logged|
|14|Self-update / releases|GitHub Releases APK, manual install|unchanged, not Drive|GitHub|never|none|update kills Explore, restart|

## Migration order
1. PR39 merge, token entry, pad relay toggle on, Drive dual-write compare 1 week.
2. Mark listener WS + hook wake, cron 1m to 5m backstop after proven.
3. Result publish relay + Drive parallel, phone READY from relay.
4. Song download relay, merge/reload unchanged, Drive archive.
5. Layout cleanup + ASK bundle types.
6. Explore approval, then Explore transport (separate PR, Neon/Claude review).
7. Sync library relay list, Drive mirror.
8. Retire gmail.send scope/ping only after relay proven; keep drive.file for archive/Gemini.

## Risks / invariants
- Dedupe everywhere: bundle id watermark, lock, email+relay+watcher triple wake.
- Backup before merge, yours-wins conflicts, foreign songs untouched: transport-independent.
- Token hygiene: never screenshot dashboard token field, never chat/log, rotate on leak.
- Relay TTL cleanup >7d not built; DO storage 5GB free, bundles ~MBs, add scheduled delete.
- CF plaintext visibility; client-side bundle encryption later if wanted.
- Offline phone: queue bundle, Drive fallback when relay unreachable, status names transport used.
- Screenshot verification rule: file size + step id before reporting Explore findings.

## README architecture draft
Phone pad/Explore -> relay Worker+DO (seconds, WS wake) -> Mark listener ->
transcribe/edit/verify -> result bundle relay + Drive archive -> READY merge/reload.
Drive Agent Bridge remains archive, fallback, Gemini bridge.
