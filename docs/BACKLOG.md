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
