# Draw a chord in the piano roll (verified 2026-12-22)

Why: live recording via sequential taps makes a note run, not a chord.
Piano roll gives aligned starts and controlled lengths.

1. SEQUENCE tab (tap y=0.055, banner covers tab tops). Sequence slots:
   8 per page, arrow right for next page. Empty slots are grey.
2. Select empty slot, set keyboard source: keyboard button (0.137,0.478)
   turns pads teal with CHOOSE...; tap the Quokka pad. Keyboard grid
   (BEND strip left) appears.
3. Editor opens by DOUBLE-TAP on a sequence slot (long-press unreliable).
   Empty sequence may not open editor: seed it by recording one note
   (record 0.357,0.122, tap a key, record off, play/stop 0.25,0.122),
   then double-tap, then tap the seed note in editor to delete it.
4. Piano roll: time across (1.1-1.4+), pitch down left edge (C labels).
   Snap 1/16. Pencil tool selected by default.
   - Tap grid = create note (1/16 long).
   - Drag note right edge = extend length.
   - Drag note body = move (snaps).
   - Tap existing note = delete.
   - Plain swipe on empty grid scrolls; it does not draw.
5. Verified geometry (1080x2340): bar start x=0.107, 1.2 x=0.325,
   1.3 x=0.542, 1.4 x=0.760. Row height ~0.026/semitone.
   C4 y=0.575, E4 y=0.471, G4 y=0.393 (view scrolled C3-C5).
   Note: taps at x=0.15 for E/G landed at 1.2; create then drag body
   left to align at 1.1, or tap closer to x=0.12.
6. Verified result: C4+E4+G4, all starting 1.1, held to ~1.4, 1 bar,
   96 BPM. Tyler confirmed it sounds like a chord.
7. CLEAR button (0.61,0.478) clears current sequence with confirm dialog.
