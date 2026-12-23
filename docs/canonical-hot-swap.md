# Canonical Song Hot-Swap Overwrite & Pad Preservation

## Context (Dec 23, 2026 Bug)

When Tyler tapped the glowing `READY` floating pad after Mark published a new version of `MarkVMHouse.koala` to Google Drive (`Agent Bridge`), sync ran and skipped replacing `MarkVMHouse.koala` because Koala had modified the local file (size/timestamp/documentId changed). Because the overlay banner only printed aggregate counts (`0 downloaded, 0 already synced, 1 skipped`), the skip was silent and Tyler had to manually delete `MarkVMHouse` inside Koala's LOAD menu and sync again.

## Behavior & Design Decisions

### 1. Canonical vs. Foreign Song Rules
| Song Category | Tracked in `SyncRecordStore`? | Drive Changed? | Sync Action |
|---|---|---|---|
| **Mark-published canonical** (unmodified locally) | Yes | Yes | Replace in place |
| **Mark-published canonical** (modified ONLY on `INSTRUCTIONS` pad, uploaded) | Yes | Yes | Upload `INSTRUCTIONS` first → replace in place (no backup clutter) |
| **Mark-published canonical** (modified beyond `INSTRUCTIONS` pad, OR `INSTRUCTIONS` upload failed) | Yes | Yes | Upload `INSTRUCTIONS` first → create verified backup `<Song>-backup-YYYYMMDD-HHMM.koala` → replace in place |
| **Mark-published canonical** (Drive unchanged) | Yes | No | `ALREADY_SYNCED` — keep local edits untouched |
| **Foreign / user song** (never downloaded from Agent Bridge by Macro Bar) | No | Any | `SKIPPED` — never overwritten |

### 2. INSTRUCTIONS Pad Preservation Strategy (Documented Choice)
**Chosen approach: Upload-first + Mark re-publish (with timestamped backup safety net).**

- `KoalaSongSyncer` executes `KoalaInstructionsUploader` **before** downloading or replacing any `.koala` file in Koala's `songs` folder.
- Any new/changed local `INSTRUCTIONS` pad audio is uploaded to `Agent Bridge/instructions-inbox/` while the local copy is still intact, so Mark receives the instruction and can re-publish on the next turn.
- Why **not** on-device `.koala` zip re-injection?
  - Mutating and re-packing Mark's freshly generated `.koala` archive on-device risks `sampleId` collisions, broken `sampler/sampler.json` frame metadata, or re-planting an already-processed instruction back onto Mark's clean revision.
- **Failure safety net**: If the local `INSTRUCTIONS` pad holds un-uploaded non-silent audio because Drive upload failed (e.g., network error or HTTP 403/503) or no upload target is configured, Macro Bar automatically creates `<Song>-backup-YYYYMMDD-HHMM.koala` before replacing so Tyler's local recording is never lost.
- **No spurious re-uploads**: Macro Bar ignores `*-backup-YYYYMMDD-HHMM*.koala` files during `KoalaInstructionsUploader` scans.

### 3. Drive Duplicate Deduplication
When multiple Drive files in `Agent Bridge` share the same canonical name (case-insensitive), both `KoalaSyncPlanner` and `DriveReadyDetector` compare parsed RFC3339/ISO-8601 `modifiedTime` instants, pick the newest revision, and ignore older duplicates (reporting each ignored older copy with an explicit `SKIPPED` reason).

### 4. Status Overlay Clarity (No Silent Skips)
`KoalaSyncFormatter.formatOverlaySummary()` displays the aggregate header line followed by per-song lines showing `downloaded`, `replaced` (including any backup filename), `skipped`, and `failed` plus the exact reason per song.

---

## Manual Verification Checklist (Full Floating Pad Loop Without Deleting Song)

### Preconditions
- [ ] Build from `fix/canonical-hot-swap` installed on phone.
- [ ] Google Drive signed in (with `drive.readonly` + `drive.file`) and `Agent Bridge` folder selected.
- [ ] Koala SAF root granted, Write Probe `PASSED`, Accessibility Service enabled, Auto-reload ON.
- [ ] Floating `INSTRUCTIONS` pad running over Koala Sampler.

### Scenario A: Full Pad Hot-Swap Loop (No Manual Delete)
- [ ] Start with `MarkVMHouse.koala` already synced by Macro Bar and open in Koala Sampler.
- [ ] Make a quick tweak inside Koala (e.g., trigger/save or tweak BPM) so the local `MarkVMHouse.koala` file's timestamp/size changes on disk.
- [ ] Tap the yellow floating `INSTRUCTIONS` pad → confirm pre-record sync runs cleanly and recording starts.
- [ ] Speak a change request for Mark (e.g., "bump BPM to 126 and brighten the hi-hat"), tap pad to stop & upload → confirm pad enters `MARK WORKING`.
- [ ] Wait for Mark to publish updated `MarkVMHouse.koala` to `Agent Bridge` → confirm pad glows `READY - TAP TO SYNC`.
- [ ] Tap the glowing `READY` pad **without** opening Koala LOAD menu or deleting `MarkVMHouse`.
- [ ] Confirm sync overlay clearly lists:
  - [ ] `replaced MarkVMHouse.koala` with reason (and backup filename `MarkVMHouse-backup-YYYYMMDD-HHMM.koala` if non-instruction edits were made).
  - [ ] No silent skips.
- [ ] Confirm Koala auto-reloads `MarkVMHouse` and the updated version (e.g., new BPM/samples) is active immediately.
- [ ] Confirm pad returns to yellow `INSTRUCTIONS` (Idle) state.

### Scenario B: Foreign Song Protection
- [ ] Create a local song in Koala that Macro Bar never downloaded (e.g., `TylerOriginal`).
- [ ] Place a file named `TylerOriginal.koala` in `Agent Bridge`.
- [ ] Trigger Sync → confirm `TylerOriginal.koala` is **not** overwritten, original song plays identically in Koala, and the status overlay explicitly shows `skipped TylerOriginal.koala: ... (foreign song, not created by Macro Bar)`.

### Scenario C: Drive Duplicate Dedupe
- [ ] Upload two Drive files both named `MarkVMHouse.koala` with different `modifiedTime` values to `Agent Bridge`.
- [ ] Trigger Sync → confirm Koala receives the **newest** `modifiedTime` version, the older duplicate is ignored and shown as `skipped MarkVMHouse.koala: older Drive duplicate...`, and no duplicate `.koala` file is written to Koala's `songs` folder.
