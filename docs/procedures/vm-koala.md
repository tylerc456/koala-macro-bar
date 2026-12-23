# Koala on Mark's VM (proven Dec 22, 2026)

Mark runs his own desktop Koala instance on his Linux VM, composes there,
and ships songs to Tyler's phone as `.koala` files through Drive. Tyler
imports with Koala MENU > LOAD > IMPORT SONG. Round trip proven Dec 22,
2026 with MarkVMTest.koala (909 clap, recorded hits, 110 BPM), imported
and heard on Tyler's phone.

This replaces the screenshot-upload-analyze-act loop for composition:
songs are generated and edited as data, with exact timing. Explore Mode
remains for things that genuinely need Tyler's phone UI.

## Why not Koala Connect

Koala Connect (shipped v2.0.26, Nov 17, 2026) links two Koalas on the
same Wi-Fi to work on the same song live. Mark's VM is not on Tyler's
LAN, so live sync does not work directly. File transfer via Drive is
the route. Tailscale could bridge the LAN later; discovery over VPN is
hit-or-miss and untested.

## Getting desktop Koala running on the VM

- Desktop Koala 2.0.35-2 (Linux, Dec 15, 2026) from koalasampler.com;
  Linux/Mac/Windows/Raspberry Pi builds free "for now" as of Dec 22,
  2026. Installed per-user: `~/.local/bin/koala`, app under
  `~/.local/share/koala-sampler/`, songs in `~/Documents/Koala Sampler`,
  Basics pack in `~/.local/share/Koala/packs`.
- Installer flags used: `--yes --no-plugins --no-koalafx
  --no-desktop-entry`. Inspect the install script before running it.
- Missing `libGLESv2.so.2` / `libEGL.so.1`: `apt-get update` hung on
  this VM. Fix was downloading Ubuntu debs directly from
  archive.ubuntu.com (`libgles2`, `libegl1`, `libglvnd0`,
  1.7.0-1build1_amd64), extracting under `~/workspace/koala-vm/libs`,
  and launching with
  `LD_LIBRARY_PATH=~/workspace/koala-vm/libs/usr/lib/x86_64-linux-gnu`.
- Display: Xvfb `:99`, 1080x1920x24, `LIBGL_ALWAYS_SOFTWARE=1`. Koala
  window opens ~640x1136 portrait at origin.
- Driving the UI: `~/workspace/koala-vm/drive.py` (python-xlib in
  `~/workspace/koala-vm/pylibs`) supports `click:x,y`, `wait:s`,
  `shot:path`. Local clicks, no Drive loop.
- Gotcha: the SAMPLES browser only opens when the window is widened to
  ~900px. Resize via X configure. At default 640px wide, clicking
  SAMPLES does nothing.
- Gotcha: text dialogs (e.g. Save As) need explicit X input focus on
  the dialog window before synthetic keystrokes land.

## Audio clock: JACK dummy driver

With no sound card, Koala's audio thread dies ("Audio thread is dead"
in the log), the UI stays responsive, but transport and recording do
not advance. ALSA null PCM config made PortAudio crash.

Working fix: JACK with the dummy driver.

- `jackd2` deb downloaded from archive.ubuntu.com and extracted to
  `~/workspace/koala-vm/jack` (no system install).
- Run: `JACK_DRIVER_DIR=~/workspace/koala-vm/jack/usr/lib/x86_64-linux-gnu/jack
  ~/workspace/koala-vm/jack/usr/bin/jackd -d dummy -r 48000 -p 512`
  with `XDG_RUNTIME_DIR` set.
- Then launch Koala. PortAudio opens a stream against JACK, the
  transport runs, sequence recording works. Silent, but timed
  correctly. Tyler's ears are the final check on musical quality.

## Song format: plain JSON in a zip

A saved song `~/Documents/Koala Sampler/songs/<name>.koala` is a plain
zip containing:

- `song.json` - name, platform, version, selected pad, section
- `sequence.json` - bpm, beatsPerBar, quantize settings, sequences
- `sampler/sampler.json` - pads and sample metadata
- `sampler/N.wav` - sample audio per pad

Sample packs (`.kpk`) are also plain zips of FLAC samples.

Songs can therefore be generated and edited entirely as data: build the
JSON, zip it as `.koala`, upload to Drive, Tyler imports. No UI
automation needed for composition.

### Note structure (decoded Dec 22, 2026)

Each note in `sequence.json` under
`sequences[i].noteSequence.pattern.notes`:

```json
{
  "chance": 1.0,
  "length": 1024,
  "num": 12,
  "pan": -1.0078740119934082,
  "pitch": 0.0,
  "start": 0.0,
  "subPad": -1,
  "timeOffset": 0,
  "vel": 110.0
}
```

- `num`: pad index. 12 = bottom-left pad (bank A). Pads number
  bottom-up, left to right.
- Timing: 1024 ticks per 16th note, 4096 per beat, 16384 per 4/4 bar.
  Decoded by drawing a 1/16 note at bar 1 beat 1 in the piano roll:
  `timeOffset` 0, `length` 1024.
- `pitch`: semitone offset from the sample's root note. This is how
  one sampled chord (e.g. Rhodes Cmaj7 from Basics) becomes a whole
  progression.
- `length`: note length in ticks. A held chord across most of a bar
  used 14336 (3.5 beats).
- `vel`: velocity, 110 typical for recorded pad hits.

### Pad structure

`sampler/sampler.json` pads carry label, sampleId, start/end, vol,
pan, pitch, attack/release, tone, looping, oneshot, choke group, EQ,
and type (`sample`, synth types like Quokka exist but their JSON is
not yet mapped). Sample metadata records original path, root note,
source.

## Verification without ears

The VM instance is silent, so verify generated songs two ways before
shipping:

1. Load the generated `.koala` in VM Koala and screenshot: BPM, bar
   count, pads loaded as expected.
2. Export CURRENT SEQUENCE MIXED to WAV and analyze: duration matches
   bars x beats at the set BPM, FFT fundamentals per bar match the
   intended chords, peak level sane (watch clipping; pad vol ~0.45
   gave peak 0.53 on the lofi test).

Example: MarkVMLofi.koala (Dec 22, 2026), generated purely as data.
Rhodes sample from Basics (root C2 by FFT), 72 BPM, 4 bars,
Dm9-G13-Cmaj9-Am9, notes exactly on bar lines. Export verified
13.333s with correct chord fundamentals per bar.

## Transfer route and phone-side gotchas

- Upload `.koala` to the Agent Bridge folder in Drive (or attach in
  chat; chat attachments only preview, no reachable download button,
  so Drive is the reliable route).
- Tyler: download from Drive, open with Koala, or Koala MENU > LOAD >
  IMPORT SONG and pick the file.
- Gotcha (Dec 22, 2026): the Android Files app can wedge on a black
  screen after failed attempts to open unknown types (the earlier
  `.mid` experiments). Gesture-swipe back clears it. Drive/Files also
  render black in Explore Mode screenshots while wedged, so Mark
  cannot navigate them blind in that state.
- Gotcha: Koala's IMPORT SONG button did not respond to Explore Mode
  taps on Dec 22, 2026, even though LOAD and other menu items did.
  Tyler tapping it himself worked. Cause unknown.
- Retry the same day, after the Files wedge cleared: MarkVMLofi2.koala
  (Rhodes chords + 909 kick/snare/hat, 72 BPM, 4 bars, generated as
  data) went VM to Agent Bridge Drive to phone Downloads via the Drive
  app (kebab > Download opens a browser download dialog; confirm
  there). Files worked again. But IMPORT SONG still ignored Explore
  accessibility taps, long-press, and short swipe-press, and `.koala`
  has no Koala entry in Android Open-with (mime application/x-zip).
  So the loop is automated up to the LOAD SONG screen; the final
  IMPORT SONG tap needs Tyler's finger, unless Macro Bar gains a
  different gesture type that this button accepts.

## Files on Mark's VM

- `~/workspace/koala-vm/README.md` - running spike notes
- `~/workspace/koala-vm/drive.py` - X11 click/screenshot driver
- `~/workspace/koala-vm/libs/` - extracted GL/EGL libraries
- `~/workspace/koala-vm/jack/` - extracted jackd
- `~/workspace/koala-vm/MarkVMTest.koala` - round-trip proof song
- `~/workspace/koala-vm/lofi2/MarkVMLofi2.koala` - chords + drums loop
- Stretch fix (Tyler, Dec 22, 2026): pitching one sample chromatically changes its length; higher notes end early with audible clicks. Fix: STRETCH locks sample to beats/bars. MODERN and REPITCH cannot play chromatically; use RETRO/BEATS/CYCLIC. JSON: stretching=true, stretchLength=<beats> (8.0 = 2 bars observed), stretch=<algorithm enum, default 1; 2=RETRO confirmed Dec 22, 2026>.
- Tyler idea Dec 22, 2026: download .koala directly into Koala songs folder in internal storage so it appears in LOAD list without IMPORT SONG. Untested; find path via Settings > Koala folder.
- Koala folder test Dec 22, 2026: Settings > Koala folder > OPEN shows Koala/{songs,default,packs,presets,Download,...} via SAF. No Koala folder at internal storage root; Android/data appears empty in Files (scoped storage), Android/media has no Koala entry. Files Copy-to cannot reach Koala/songs. Drive list taps in Explore are unreliable (row offset/inertia opened wrong files repeatedly).
- Koala Connect bridge idea (Tyler, Dec 22, 2026): ideal UX is phone Connects to Mark's VM Koala, edits sync live. Blocker: Muse built-in Tailscale client is outgoing-TCP-only, accepts no connections, no UDP, so VM Koala cannot be discovered or accept a Connect session that way. Options: capture phone-laptop Connect protocol to assess reimplementation, feature-request direct-IP/remote Connect from Koala dev, or laptop-as-peer with Mark syncing data to it.
- Feature request sent Dec 22, 2026 to support@koalasampler.com (Tyler approved exact text): Koala Connect across networks via connect-by-address or documented protocol/ports. No prior online discussion of remote Connect found Dec 22, 2026; official docs say same Wi-Fi only.
- Stretch enum confirmed Dec 22, 2026: stretch=2 is RETRO (Tyler verified in app, clicks gone). Tyler prefers BEATS for Rhodes sample; MarkVMLofi4 built with stretch=3 (guessed BEATS, following manual order MODERN/RETRO/BEATS/REPITCH/CYCLIC), unconfirmed.
- Macro Bar Koala Sync idea (Dec 22, 2026): Tyler rejected laptop-as-peer (sync the phone directly instead). Koala manual says the Koala folder "shows up as 'Koala' in other apps' file pickers", implying a DocumentsProvider, so ACTION_OPEN_DOCUMENT_TREE may grant Macro Bar persistent access to Koala/songs despite app-scoped storage. Direct Android/data grants are blocked on Android 11+ and MANAGE_EXTERNAL_STORAGE still excludes other apps' Android/data, so neither is a route. Unknown: whether Koala's provider allows file creation (may be read-only for backup) and whether LOAD sees new files without restart. Antigravity prompt drafted Dec 22, 2026 (~/workspace/proactivity/koala-macro-bar-sync/antigravity-koala-sync-prompt.txt) as probe-first: grant + test-write gate, then manual one-tap Drive-to-songs sync, never overwriting songs Macro Bar did not create. Tyler copied the prompt Dec 22, 2026 evening ready to submit to Antigravity; Mark recommended the strongest Claude Opus option on High effort.
- Antigravity quota (Tyler, Dec 22, 2026): weekly, not monthly; 68% weekly remaining that evening, 5-hour limit separate and refills. Quota constraint softer than assumed. Claude Opus allowance in Antigravity is tiny by comparison (hit its limit during file-reading on Dec 22, 2026, reset 12:37am); switching the same session to Gemini Neon preserved context and finished the build.
- Koala Sync built Dec 22, 2026: PR #16 (probe-first SAF grant + test-write gate, then one-tap Drive-to-Koala/songs sync; never overwrites songs Macro Bar did not create, refuses to overwrite its own copy if modified in Koala, MD5+size verify, .partial-then-rename) merged with Tyler's approval; build 33 installed on his phone that evening. Updating Macro Bar kills any live Explore session (the driving app replaces itself), so restart Explore after an update before driving tests. Probe verdict still pending as of Dec 22, 2026 evening: Grant + Test write decides whether Koala's DocumentsProvider allows file creation. First sync pulls every .koala in the Agent Bridge root (MarkVMTest, Lofi2, Lofi3, Lofi4).
- Koala Sync probe PASSED Dec 22, 2026 20:34 CST: provider com.elf.koalasampler.documents, persisted read+write grant, songs docId koala:songs, flags SUPPORTS_DELETE|DIR_SUPPORTS_CREATE|SUPPORTS_RENAME, create/write/readback/delete verified. BUT Sync songs now hung >2min at Working with no log entry/summary (build 33). Busy state also lingered after grant until activity revisit.
- Antigravity CLI (agy 1.6.2) installed on Mark VM Dec 22, 2026, signed in as tylerc456@gmail.com AI Pro via manual OAuth code. Headless: agy -p prompt --model gemini-4-neon-high. Quota Dec 22 evening: Gemini weekly 62%, 5hr 82%; Claude/GPT weekly 47%, 5hr 0% (resets 12:37am CT). Mark can submit Antigravity prompts directly after Tyler approves exact text.
- Stretch enum mapping exercise Dec 22, 2026 evening (VM): StretchEnum0-5 all load, preserved in JSON, no crash. 1=MODERN (default+manual), 2=RETRO (Tyler phone-verified), 3=BEATS/4=REPITCH/5=CYCLIC by manual order (strong inference; TIMESTRETCH modal would not open via synthetic clicks on desktop, so 3 not visually confirmed). 0=none/unused guess. Full map: procedures/vm-koala-map.md, shots ~/workspace/koala-vm/map-shots/.
- Stretch picker Dec 22, 2026 follow-up: Tyler tip red strip atop selected region in waveform editor opens algorithm selector. VM desktop equivalent purple 1 BAR bar (y~110/1136) inert to synthetic click/hold/drag/double even after trim; QUALITY/chevron work. Verify enum on phone via red strip; 3=BEATS remains strong inference.
- Koala Sync FIXED build 36 (PR #18) verified Dec 22, 2026 21:10 CST Explore: grant persisted, drive.readonly OK. Sync 1: 1 downloaded (MarkVMLofi4.koala 834.5KB new), 3 skipped already-exists-not-created (A-MarkVMLofi3, MarkVMLofi2, MarkVMTest), 0 failed, ~1s, phase log live. Sync 2 idempotent: 0 downloaded, 1 already synced, 3 skipped. Koala LOAD showed MarkVMLofi4 without app restart; loaded 72BPM. Red strip (1 BAR, y~0.108) tap opens TIMESTRETCH picker on phone; BEATS highlighted, so stretch=3=BEATS VERIFIED. Enum: 1 MODERN,2 RETRO,3 BEATS,4 REPITCH,5 CYCLIC.
