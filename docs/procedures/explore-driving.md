# Explore Mode driving

- ASK button starts Explore, foregrounds Muse, taps composer mic. Tyler
  speaks and sends. Mark detects a fresh session in Drive Explore folder
  (started within ~3 min, no done action) - no "Explore mode" tag needed.
- Action files: step-NNN-action.json in the session folder; app polls ~10s,
  executes, uploads next screenshot. Actions: tap, long_press, swipe,
  global (home/recents/notifications/quick_settings), batch (max 50 steps,
  no nested batch), back, done, stop.
- Helper: ~/workspace/koala-macro-bar/drive.sh <session_dir> <folder_id>
  <step> with action JSON on stdin; uploads, waits, downloads screenshot.
- Screenshot download can lag; if download fails, wait ~5s and retry once.
- Home screen: page 1 is calendar widget. Swipe left for page 2:
  Koala Macro Bar top-left, Calculator, Storage/Music/Koala (0.498,0.483)/
  YT Music/Maps row, Muse (0.314,0.72), Gemini, Antigravity (0.682,0.72),
  Files. Home action lands on page 1, so batch home+swipe+icon tap.
  Note: an extra swipe lands on page 3 (empty); swipe back right.
- Explore banner covers top ~10% of screen; taps there are intercepted.
  Koala tabs (SAMPLE/SEQUENCE/PERFORM) sit under it: tap tab at y=0.055.
- Floating bar overlays left edge; avoid targets under it.
- End every session with a done action and return phone to Muse
  (home, swipe, Muse icon) unless Tyler says otherwise.
