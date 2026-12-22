# Procedure documentation

Verified UI procedures for driving apps (mainly Koala Sampler) via Explore Mode.
Purpose: Mark reads these before driving, batches known steps without a
screenshot per click, and only falls back to screenshot-by-screenshot
exploration for unmapped actions. Every new verified discovery gets added
here and pushed to this repo.

Conventions:
- Coordinates are normalized (0-1) for Tyler's 1080x2340 screen.
- "Verify" means screenshot and check state before continuing.
- Batch only steps whose starting state is already verified.
- Record failures and traps, not just successes.

Index:
- explore-driving.md - session protocol, home screen map, batching rules
- koala-load-quokka.md - load Quokka synth onto an empty pad
- koala-piano-roll-chord.md - draw aligned chord notes in sequence editor
- koala-ui-map.md - mapped screens and coordinates
