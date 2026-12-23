# VM Koala map (Dec 22, 2026 evening)
Window 640x1136 portrait, Xvfb :99. Screenshots ~/workspace/koala-vm/map-shots/.
drive.py now also supports hold:x,y,seconds and drag:x1,y1,x2,y2.

## Stretch algorithm enum — verdict
Generated StretchEnum0-5.koala (Rhodes pad12, stretching:true, stretchLength:4.0) into ~/Documents/Koala Sampler/songs/, loaded each via hamburger>LOAD. All six load, no crash, enum value preserved verbatim in default/sampler/sampler.json after load. 1 BAR top bar displayed correctly for stretchLength 4.0.
- 0 = (no algorithm / off placeholder) — loads, preserved; not a named mode. GUESS: unused/none.
- 1 = MODERN — fresh pads default stretch:1; manual: "MODERN is the default". VERIFIED by default+manual.
- 2 = RETRO — Tyler verified on phone Dec 22. VERIFIED.
- 3 = BEATS — manual order MODERN/RETRO/BEATS/REPITCH/CYCLIC + Tyler ear preference consistent. STRONG INFERENCE, not visually confirmed: TIMESTRETCH modal (tap "1 BAR" top bar) would not open via synthetic X clicks/hold/drag on desktop build — known picker unreliability. Phone check still worthwhile.
- 4 = REPITCH — manual order. INFERENCE.
- 5 = CYCLIC — manual order, loads fine. INFERENCE.
Manual: MODERN+REPITCH cannot play chromatically; RETRO/BEATS/CYCLIC can.

## Coordinates (640x1136)
- Tabs: SAMPLE (90,42), SEQUENCE (260,42), PERFORM (435,42), hamburger (565,42)
- Hamburger menu (right column x~505): NEW y~110, LOAD y~175, SAVE, SAVE AS, RECORD SONG, RESAMPLE LOOP, EXPORT y~480, SETTINGS y~545, HELP. Menu also shows Song name/size/storage card top-left.
- LOAD SONG modal: IMPORT SONG + Sort A-Z top; rows ~70px tall starting y~290 (MarkVMLofi), each row name+size, X delete right. Selecting prompts SAVE SONG / DISCARD CHANGES (285,655) / CANCEL if dirty. Load lands on SEQUENCE tab.
- SAMPLE: waveform panel SAMPLE/MIX side tabs right edge (590,180)/(590,315). EDIT (525,450) toggles waveform panel open/closed. DELETE below it.
- Editor pages (arrows 55,365 / 535,365): p1 ONE SHOT/REVERSE/LOOP; p2 ATTACK/RELEASE/TONE (sliders, fill = value); p3 CHOKE: OFF / STRETCH (toggle) / QUALITY dropdown.
- STRETCH on: top bar shows length (1 BAR / 2 BARS) = stretchLength beats/4. Tap top bar should open TIMESTRETCH modal (length + algorithm + PREVIEW) per manual; synthetic clicks failed on desktop.
- QUALITY opens panel: PRESET dropdown (PRISTINE etc). Binary strings: quality modal also has SAMPLERATE, BIT DEPTH, INTERPOLATION sections.
- MIX side tab: EQ graph (+-12dB, 100/1k/10k nodes), ENABLED, RESET EQ, MAIN bus dropdown.
- Knobs VOL (85,475), PITCH (230,475), PAN (375,475). Clicking knob opens numeric entry pad (PITCH semis -12..12 verified).
- Pads: 4x4 grid, bottom row y~945, pad12 bottom-left (85,945), numbering bottom-up left-right (12-15 bottom, 0-3 top). Banks A-D bottom, SAMPLES browser bottom-right (needs ~900px window width).
- SEQUENCE: play (150,125), record arm (215,125), BPM (345,125), metronome, sequence slots 2 rows x4 (slot1 120,320; long-press slot = COLOR tooltip), keyboard icon (85,500) -> CHOOSE pad -> keyboard mode grid + PENTATONIC scale selector + lock/gear. ARP, CLEAR, 4 BARS dropdown row y~500.
- PERFORM: play/record/BPM row, sequence slots, VANILLA/STRAWBERRY FX banks, 8 FX pads (CRUSH/PITCH/COMB/RING/REVERB/STUTTER/GATE/FILTER), HOLD, MIXER bottom-right.
- SETTINGS modal: GENERAL/AUDIO/MIDI/EXTRAS tabs. GENERAL scrollable: version 2.0.35(2) SAMURAI+MIXER, one-shot default, hold to record, count in, pitch snap, waveform handles, Import Audio, warn delete, Licence, Koala Connect toggle (off in VM). OK (365,1000).
- EXPORT menu: SELECTED SAMPLE, ALL SAMPLES, CURRENT SEQUENCE, ALL SEQUENCES, SHARE KOALA SONG, KIT (BANK A), SEND TO OTHER KOALA, CURR SEQUENCE MIDI, ABLETON DRUM RACK.

## JSON <-> UI correlation (sampler.json pads[], only loaded pads present)
- vol 0-1 -> VOL knob; pan 0.5=center -> PAN knob; pitch semitones (-12..12 UI) -> PITCH knob
- attack/release/tone 0-1-ish -> p2 sliders (release 0.35 showed ~35% fill; attack 0.02 sliver) VERIFIED visually
- oneshot/looping/reverse "true"/"false" strings -> p1 toggles (highlighted = on)
- chokeGroup 0 -> "CHOKE: OFF"; nonzero = group number (inference)
- stretching bool -> STRETCH toggle + top bar; stretchLength beats (4=1 BAR, 8=2 BARS) VERIFIED; stretch enum above
- quality "Original" + interpolation "Classic" + bitDepth -> QUALITY modal PRESET/SAMPLERATE/BIT DEPTH/INTERPOLATION
- eq.enabled "false", eq.lo/mid/hi freq/gain/q/type -> MIX EQ graph nodes (100/1k/10k, +-12dB)
- bus -1 -> MAIN dropdown in MIX (inference: -1=main); muted bool; label = pad label; start/end/zoomStart/zoomEnd frames = waveform selection; sampleId -> samples[] metadata (rootNote, originalPath)
- cyclicPeriod 20, quantumLoop/quantumDecay, pingpong, xfade, hasLoopPoint/loopPoint: loop modal fields (binary strings CROSSFADE/QUANTUM LOOP/PING PONG/LOOP POINT)
## song.json
name, selectedPad, section (tab), keyboardMode, keyboardScale ("Pentatonic"), padEditorShowing, sequencePage, version, platform. UI state persists here — generating songs, set name/selectedPad sensibly.
## sequence.json
bpm, beatsPerBar, currSequenceId, quantizeDivision, metronome, sequences[].noteSequence.pattern.notes[] {num,timeOffset,length ticks 4096/beat,vel,pitch semis,pan,chance,subPad,start}.

## Explore planning takeaways
1. Phone UI mirrors desktop layout: tabs top, editor 3 pages, MIX=EQ. Batch: SAMPLE>pad>EDIT>page arrows>toggle.
2. Load lands on SEQUENCE; dirty song prompts DISCARD — plan for dialog.
3. Knob click = numeric entry on desktop; on phone likely drag — don't assume.
4. TIMESTRETCH modal tap target is top bar, but synthetic taps unreliable; prefer generating stretch as data.
5. Keyboard mode: SEQUENCE>keyboard icon>choose pad; scale selector bottom.

## Stretch picker follow-up Dec 22, 2026 (Tyler tip)
Tyler: waveform editor open, hit STRETCH, little red section at top of selected part opens algorithm selector. In VM desktop that strip is the purple "1 BAR" bar above waveform (y~110 in 640x1136, over selected region; trimming selection shrinks bar to selection). Retested StretchEnum3: click/hold 2s/drag/double-click/various press durations across bar, STRETCH toggle off/on, trimmed selection then bar click — picker still would not open on desktop synthetic clicks, while QUALITY dropdown and chevron menu open fine. Full waveform editor (chevron>EDIT) selection strip click only deselects. Conclusion: desktop build/touch handling blocks this picker; phone tap on red strip is the verification route. Enum verdict unchanged: 3=BEATS strong inference, not visually confirmed in VM.
