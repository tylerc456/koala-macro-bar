# Backlog

Potential future development, not scheduled. Revisit when the pain it
addresses actually shows up.

## Explore Mode latency

Done 2026-12-22 (PR #12): half-resolution JPEG screenshots instead of
full PNGs, action polling 10s -> 2s.

If Explore step latency is still a problem after that, in order:

### 1. Accessibility tree instead of pixels

Android can report the UI element tree (labels + bounds) as structured
text. For standard apps (Antigravity, Settings, Muse) that gives exact
tap coordinates with no vision step and a tiny payload. Fails on
canvas-drawn apps like Koala Sampler, where the tree is nearly empty,
so: tree when available, screenshot when not.

Note: reading window content requires widening the accessibility
service config (`canRetrieveWindowContent="true"`), which was
deliberately kept off. Weigh that permission change before building.

### 2. Direct connection instead of Drive polling

A websocket (or similar push channel) between the app and the agent
would eliminate polling delay entirely. Biggest architectural change
of the options; Drive currently works through the user's own account
with no server to run. Only worth it if latency still hurts after
the JPEG/polling fixes and the accessibility tree.

### Rejected: on-phone vision model

Considered 2026-12-22. A small local model parsing the screen into a
text summary shrinks the upload but does not remove polling delay,
adds download size / battery / heat, and puts a weaker, error-prone
pair of eyes between the agent and the screen. Not pursuing.

## Koala MIDI import on Android

Tested 2026-12-22, does not work as documented. Manual says drop a
.mid on a sequence slot or open it from the browser; notes map to
pads from bank A pad 1. In practice on Tyler's S23: Koala's own
browser and the SYSTEM picker (Settings > General > Import Audio)
both filter .mid out; opening a .mid with Koala from Drive/Downloads
gives a black screen and no sequence. Watch out: Drive uploads with
audio/midi type download as .mid.rtx, which Koala rejects outright;
upload as application/octet-stream.

Next steps if revisited: ask Koala support (support@koalasampler.com)
how Android MIDI import is meant to work, or test drag from the
samples browser onto a sequence slot. Until then, piano-roll drawing
via Explore is the route (docs/procedures/koala-piano-roll-chord.md).
