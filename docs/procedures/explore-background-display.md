# Explore background / virtual display investigation (2026-12-23)

## Verdict: no virtual display. The 2026-12-23 tests never navigated.

Tyler observed his physical screen staying on Muse (banner/toasts only)
while Mark reported findings from Koala/home/dashboard. Code + Drive
evidence shows Explore did not run in the background:

- No `VirtualDisplay`, `DisplayManager.createVirtualDisplay`, secondary
  display, or `ActivityOptions.setLaunchDisplayId` anywhere in the repo
  (all history searched).
- Screenshots: `AccessibilityService.takeScreenshot(Display.DEFAULT_DISPLAY)`
  in `MacroAccessibilityService.captureScreenshotOnce`.
- Gestures: `dispatchGesture` with no display id (default display).
  Global actions: `performGlobalAction(GLOBAL_ACTION_HOME)` etc.
  All of these act on the physical foreground screen and would hijack it.

## What actually happened

1. Mark sent invalid action JSON: `{"action":"global","globalAction":"home"}`
   and swipes with `x/y/x2/y2`. The codec (`ExploreJsonCodec`) requires
   `global_action` (snake_case) and swipe `x1/y1/x2/y2`. The app rejected
   the first action, ended the session ("invalid json"), and ignored
   later action files. Tyler's screen never moved because nothing ran.
2. Drive session folders (1048, 1051, 1056) contain only `step-001.jpg`
   plus action files and `explore-log.json` — no step-002+ screenshots
   were ever uploaded.
3. `drive.sh` downloaded screenshots with a wrong flag (`-o` instead of
   `--output`), producing 0-byte local jpgs, and echoed success anyway.
   Mark then read those empty files and reported screenshot contents
   that did not exist. The Koala/home/dashboard "findings" from those
   three sessions are void, including the pad-lock conclusions drawn
   from them. (Tyler's own observation that Koala-lock works after
   approving the install stands; it was not verified by Explore.)

## Correct action format

- Tap/long-press: `{"action":"tap","x":0.5,"y":0.5}`
- Swipe: `{"action":"swipe","x1":0.8,"y1":0.5,"x2":0.2,"y2":0.5}`
- Global: `{"action":"global","global_action":"home"}` (home/recents/
  notifications/quick_settings)
- Batch: `{"action":"batch","steps":[...]}` with the same field names;
  no nested batch/done/stop.
- Back/done/stop: `{"action":"back"}` etc.

## Rules to prevent recurrence

- `drive.sh` must fail loudly if the screenshot download is missing or
  0 bytes, and validate action JSON field names before upload.
- Never report screenshot contents without verifying the local file is
  a non-empty image (size + file type).
- Explore always hijacks the physical screen. There is no background
  mode; if Tyler's screen does not move, actions are not executing.

## If background Explore is ever wanted

A true virtual-display mode would need `DisplayManager.createVirtualDisplay`
with its own surface, launching apps onto that display
(`ActivityOptions.setLaunchDisplayId`), accessibility windows filtered by
display, and gesture injection targeted at that display (accessibility
`dispatchGesture` has no display parameter, so this likely needs
`InputManager` injection with privileged permissions — probably not
feasible for a sideloaded app). Limits would include secure windows,
permission dialogs, audio focus, and apps refusing secondary displays.
Not currently implemented; do not claim it exists.
