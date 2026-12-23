# Current-song handoff + three-way merge

Tyler design, Dec 23 2026: tap smart pad (light bulb / IDEA) while working on any song,
hand that song to Mark, keep editing while he works, sync returns merged song under same
name. No swapping to MarkVMHouse.

## Architecture (phone-side, simplest robust)

1. Pad recording stops -> upload: best-effort SAVE tap if Koala save dialog showing, detect
   current song = most recently modified `.koala` in Koala/songs (backups/partials/mark-alt
   excluded), copy as BASE to app cache `handoff/base.koala` + `record.json`, upload song to
   `instructions-inbox/handoff-<stamp>-<Song>.koala` with instructions audio; metadata JSON
   carries `handoff_song_name` + `publish_back_as`.
2. Mark edits that exact song, publishes to Agent Bridge root under same name.
3. READY tap sync: if handoff record matches Drive song name, syncer three-way merges
   base / yours (phone now) / mine (Drive return) instead of plain replace, even for foreign
   songs (handoff is explicit consent to overwrite that song).
4. Always timestamped backup of yours before merge. Conflicts: yours wins, mine preserved
   in-song as alternate pad/sequence where possible plus whole `-mark-alt-<stamp>.koala`
   song; sync status lists conflicts, applied-Mark and kept-yours counts. Handoff cleared
   only after successful merge write.

## Merge units

Sampler pads by pad index (+ samples/audio, sampleId remap for alternate), sequences by
index (conflict appends mine), mixer buses by index + master, song.json/sequence.json
scalar keys, other zip entries by path. Yours-only kept, mine-only applied, both-changed
yours wins + alternate + report.

## Limits

- Unsaved in-RAM Koala edits not yet written to songs folder cannot be captured; save in
  Koala before tapping pad for exact handoff. Most-recently-modified detection can pick the
  wrong song if another song file was touched after current song last saved.
- Mixer/scalar conflicts have no in-song alternate slot; mine preserved in -mark-alt song.
