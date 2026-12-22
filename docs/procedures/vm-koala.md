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

## Files on Mark's VM

- `~/workspace/koala-vm/README.md` - running spike notes
- `~/workspace/koala-vm/drive.py` - X11 click/screenshot driver
- `~/workspace/koala-vm/libs/` - extracted GL/EGL libraries
- `~/workspace/koala-vm/jack/` - extracted jackd
- `~/workspace/koala-vm/MarkVMTest.koala` - round-trip proof song
