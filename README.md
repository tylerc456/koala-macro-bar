# Koala Macro Bar

A minimal Android 14+ (API 34+, no root) Kotlin app that renders a compact always-on-top floating vertical macro toolbar over other apps (such as Koala Sampler), executes ordered tap sequences via `AccessibilityService.dispatchGesture()`, and includes a live Calibration Mode overlay for capturing exact `(x, y)` screen coordinates into a local `macros.json` file.

---

## Features

1. **Floating Overlay Service (`SYSTEM_ALERT_WINDOW`)**
   - Compact vertical pill (`FloatingOverlayService`) running as an Android 14+ `specialUse` foreground service.
   - Drag handle (`≡`) with screen-bound clamping, accessibility status indicator dot, dynamic macro buttons loaded from `macros.json`, **ASK** (one-tap voice instruction + Explore), **EXPLORE** trigger, instant red **STOP** button (kills macros and Explore sessions immediately), **CAL** shortcut, and **Minimize** (`—`) toggle that collapses into a draggable `K` bubble.
2. **Accessibility Gesture & Screenshot Runner (`MacroAccessibilityService`)**
   - Runs ordered tap sequences via `AccessibilityService.dispatchGesture()` with per-step `delay_ms` (and optional `tap_duration_ms`), plus `long_press`, `swipe`, `GLOBAL_ACTION_BACK`, and global system actions (`home`, `recents`, `notifications`, `quick_settings`) for Explore Mode.
   - Captures native-resolution PNG screenshots via `AccessibilityService.takeScreenshot()` (Android 11+, no `MediaProjection`) when Explore Mode is active.
   - Instant cancellation: pressing **STOP** on the overlay immediately cancels any in-progress macro or Explore session.
   - Configured with `android:canRetrieveWindowContent="false"` (never reads window accessibility trees).
3. **Calibration Mode Overlay (`CalibrationOverlayController` + `CalibrationCaptureView`)**
   - Fullscreen edge-to-edge coordinate capture layer (`event.rawX`, `event.rawY` aligned 1:1 with `dispatchGesture`).
   - Cycle through named targets (`edit_btn`, `tools_btn`, `auto_chop_btn`, `slices_4`, `color_blue`, `loop_toggle`), add new named targets (`+`), and toggle **Navigate App (Passthrough)** vs **Arm Tap Capture** so you can open nested app submenus between captures.
   - Every captured tap is saved atomically to `macros.json`.
4. **Explore Mode (Google Drive Agent Bridge) & "ASK MARK" Voice Flow**
   - Lets an external agent (such as Mark) autonomously explore or drive another app (e.g., Koala Sampler) via a shared Google Drive folder (`Agent Bridge/explore/<YYYY-MM-DD-HHMM>/`).
   - One-tap **ASK** button on the floating bar captures a spoken instruction via Android `SpeechRecognizer` over the active app, uploads `instruction.txt` + `step-001.json` (`instruction` field), and starts driving immediately.
   - **Zero on-device vision APIs or API keys** — the phone only captures screenshots (plus optional voice transcript via Android speech recognition), uploads them, polls for JSON action instructions, and executes gestures.
   - Runs as a dedicated foreground service (`ExploreForegroundService`) with a WakeLock + `FLAG_KEEP_SCREEN_ON` overlay banner (`"Exploring - step N - tap STOP to end"`), retry/backoff on transient Drive/network errors, hard safety caps, and an auditable local + Drive `explore-log.json`.
5. **Pre-populated `4-Slice Blue Loop` Macro**
   - Seeded from `app/src/main/assets/macros.json` into app internal storage (`filesDir/macros.json`) on first launch.
   - Editable directly in the app's built-in `macros.json` editor or via Calibration Mode.

---

## Project Structure

```text
koala-macro-bar/
├── app/
│   ├── build.gradle.kts
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── assets/macros.json
│       │   ├── java/com/koalamacrobar/
│       │   │   ├── MainActivity.kt
│       │   │   ├── data/
│       │   │   │   ├── MacroJsonCodec.kt
│       │   │   │   ├── MacroModels.kt
│       │   │   │   └── MacroRepository.kt
│       │   │   ├── explore/
│       │   │   │   ├── AskVoiceActivity.kt
│       │   │   │   ├── AskVoiceCoordinator.kt
│       │   │   │   ├── AskVoiceOverlayController.kt
│       │   │   │   ├── DriveAuthManager.kt
│       │   │   │   ├── DriveBridgeClient.kt
│       │   │   │   ├── ExploreBannerController.kt
│       │   │   │   ├── ExploreForegroundService.kt
│       │   │   │   ├── ExploreJsonCodec.kt
│       │   │   │   ├── ExploreLogStore.kt
│       │   │   │   ├── ExploreModels.kt
│       │   │   │   ├── ExplorePreferences.kt
│       │   │   │   ├── ExploreSessionManager.kt
│       │   │   │   └── ExploreSessionRunner.kt
│       │   │   ├── overlay/
│       │   │   │   ├── CalibrationCaptureView.kt
│       │   │   │   ├── CalibrationOverlayController.kt
│       │   │   │   └── FloatingOverlayService.kt
│       │   │   └── service/
│       │   │       ├── MacroAccessibilityService.kt
│       │   │       └── MacroExecutionBridge.kt
│       │   └── res/
│       │       ├── drawable/
│       │       ├── layout/
│       │       ├── mipmap-anydpi-v26/
│       │       ├── values/
│       │       └── xml/accessibility_service_config.xml
│       └── test/java/com/koalamacrobar/
│           ├── data/MacroJsonCodecTest.kt
│           └── explore/
│               ├── ExploreJsonCodecTest.kt
│               └── ExploreSessionRunnerTest.kt
├── build.gradle.kts
├── settings.gradle.kts
└── gradle.properties
```

---

## Building the APK

### Prerequisites
- **JDK 17 or JDK 21**
- **Android SDK** with **Android 14 / 15 (`platforms;android-35`)** and Build-Tools 34/35
- `ANDROID_HOME` (or `local.properties` with `sdk.dir=/path/to/android-sdk`)

### Build Debug APK
```bash
./gradlew assembleDebug
```
The debug APK is generated at:
```text
app/build/outputs/apk/debug/app-debug.apk
```

### Run Unit Tests
```bash
./gradlew testDebugUnitTest
```

### Install on a Device via ADB
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

*(Optional)* Build a release APK (unsigned unless you configure a signing config in `app/build/gradle.kts`):
```bash
./gradlew assembleRelease
```

---

## Android 14+ Device Setup (No Root)

Open **Koala Macro Bar** on your phone and grant the required permissions from the setup dashboard (or manually via Android Settings):

### 1. Enable "Display Over Other Apps" (Overlay Permission)
- Tap **1. Display Over Other Apps -> Open** in the app, OR go to:
  **Settings -> Apps -> Special app access -> Display over other apps -> Koala Macro Bar -> Allow display over other apps**.

### 2. Enable the Accessibility Service (Android 13/14+ Restricted Settings Note)
Because sideloaded APKs installed directly from a file manager or browser are restricted by Android 13/14+ from enabling Accessibility Services immediately:
1. If **Koala Macro Bar Runner** is greyed out with *"Restricted setting"* in Accessibility Settings:
   - Go to **Settings -> Apps -> See all apps -> Koala Macro Bar**.
   - Tap the **three-dot menu (`⋮`)** in the top-right corner and select **Allow restricted settings** (authenticate with PIN/biometric).
   - *(Note: APKs installed via `adb install` usually bypass the restricted-settings prompt automatically.)*
2. Tap **2. Accessibility Gesture Service -> Open** in the app, OR go to:
   **Settings -> Accessibility -> Downloaded apps -> Koala Macro Bar Runner**.
3. Toggle **Use Koala Macro Bar Runner** **ON** and confirm.
4. Once connected, the small status dot next to the drag handle (`≡`) on the floating pill turns **green**.

### 3. Exempt from Battery Optimization
Android 14+ aggressively freezes background services unless exempted, which can kill the floating overlay, Explore Mode, or Accessibility Service during an overnight session:
- Tap **3. Battery Optimization Exemption -> Exempt** in the app and choose **Allow**, OR go to:
  **Settings -> Apps -> Koala Macro Bar -> App battery usage -> Unrestricted**.

### 4. Allow Notifications (Recommended)
- Tap **4. Notifications -> Allow** so Android displays the low-priority foreground service notifications (which also provide quick **Close Bar** and **STOP Explore** actions).

---

## Explore Mode (Autonomous Exploration via Google Drive)

> **WARNING — TEST PROJECTS ONLY**
>
> **Run Explore Mode ONLY in a throwaway / test project of the target app (such as a blank test song in Koala Sampler) — NEVER on real projects or irreplaceable work.**
> An external agent is sending live taps, long presses, swipes, back, and global navigation actions (including switching apps) to the screen. Keep the phone plugged into power and test with disposable data.

### Architecture
The app contains **no vision models, no LLM calls, and no API keys**. It acts purely as a hands-and-eyes bridge:
1. Captures a native-resolution PNG screenshot via `AccessibilityService.takeScreenshot()` (no `MediaProjection` prompt).
2. Uploads the screenshot and metadata JSON to your Google Drive `"Agent Bridge"` folder.
3. Polls Drive every 10 seconds for the external agent's next instruction (`step-NNN-action.json`).
4. Dispatches the requested action (`tap`, `long_press`, `swipe`, `back`, `global`, or a sequential `batch` of actions), waits `delay_after_ms`, and repeats.

### One-Time Google Drive Setup
1. **Google Cloud OAuth Client (for personal sideloaded builds):**
   - In Google Cloud Console, enable the **Google Drive API**.
   - Under **OAuth consent screen**, configure as External (Testing mode) and add your Google account as a Test User.
   - Under **Credentials**, create an **Android OAuth 2.0 Client ID** with package name `com.koalamacrobar` and your signing certificate's SHA-1 fingerprint.
   - **CI Persistent Debug Signing:** To ensure GitHub Actions debug APKs can install over previous builds and match a single permanent Google Cloud Console SHA-1 fingerprint, configure these 4 repository secrets under **Settings -> Secrets and variables -> Actions**:
     - `DEBUG_KEYSTORE_BASE64` — base64-encoded PKCS12/JKS keystore (`base64 -w 0 koala-debug.keystore`)
     - `DEBUG_KEY_ALIAS` — key alias inside the keystore
     - `DEBUG_STORE_PASSWORD` — keystore password
     - `DEBUG_KEY_PASSWORD` — key password
     The **Build Debug APK** workflow decodes the keystore during the build, signs `app-debug.apk` with it, and prints the APK's colon-separated **SHA-1** fingerprint in both the job log and Step Summary. (For local builds, you can pass the same `DEBUG_KEYSTORE_PATH`, `DEBUG_KEY_ALIAS`, `DEBUG_STORE_PASSWORD`, and `DEBUG_KEY_PASSWORD` environment variables, or omit them to use `~/.android/debug.keystore`.)
2. **Sign in & pick/create `"Agent Bridge"` in the app:**
   - Open **Koala Macro Bar** -> **Explore Mode (Google Drive Bridge)** card.
   - Scope note: the app always requests the narrow `https://www.googleapis.com/auth/drive.file` scope for creating/uploading files and **never** requests full Drive write/delete access (`drive`). By default, **Include `drive.readonly` alongside `drive.file`** is enabled so the app can list your existing `"Agent Bridge"` folder and read `step-NNN-action.json` files uploaded by an external agent (such as Mark). Uncheck it if your external agent uses the same OAuth client and you want strict `drive.file`-only access.
   - Tap **Sign In** and authorize your Google account.
   - Tap **Pick / Create Folder** to select your existing `"Agent Bridge"` folder (or create one in My Drive), or tap **Paste ID** to paste a Drive folder ID or folder URL. The folder ID is persisted automatically.

### How to Start & Stop an Explore Session
1. Open the target app (e.g., **Koala Sampler**) and load a **test project**.
2. Start Explore Mode from:
   - The **ASK** button on the floating macro bar to speak a voice instruction and immediately start driving (see **ASK MARK (Voice Instruction Flow)** below),
   - The **EXPLORE** button on the floating macro bar for a standard session with no voice prompt, OR
   - The **Start Explore Mode** button on the main dashboard (confirm the test-project safety prompt and switch to the target app).
3. While active, a persistent top overlay banner displays:
   `Exploring - step N - tap STOP to end`
4. **Instant Kill Switch:** Tap **STOP** on the persistent banner, **STOP** on the floating macro bar, **STOP Explore** in the ongoing notification, or **Stop Explore Mode** in the dashboard to end the session immediately (including interrupting voice capture or a running `batch` between steps).

### ASK MARK (Voice Instruction Flow)
Tapping **ASK** on the floating macro bar lets you give the external agent (Mark) a spoken goal in one tap without switching apps or typing:
1. **Starts Explore immediately:** The Explore foreground service, WakeLock, persistent top banner, and **STOP** kill switch activate right away, keeping both the Explore banner and floating macro bar visible over the foreground app.
2. **Transparent trampoline & `SpeechRecognizer`:** Because Android 14+ restricts background services from requesting runtime permissions or initiating while-in-use microphone access, the app launches a transparent, no-animation trampoline Activity (`AskVoiceActivity`, `taskAffinity=""`, `excludeFromRecents="true"`). It checks/requests `RECORD_AUDIO`, runs Android's `SpeechRecognizer` (`ACTION_RECOGNIZE_SPEECH`, `LANGUAGE_MODEL_FREE_FORM`, `EXTRA_PARTIAL_RESULTS = true`), and finishes immediately when capture completes — returning focus directly to the underlying app without pulling `MainActivity` forward.
3. **Live transcript overlay card:** While listening, a small translucent card appears beneath the Explore banner displaying live partial transcripts plus **Cancel** and **Done** buttons. Recognition finishes when you tap **Done**, when Android emits a final result, or after a silence timeout.
4. **Uploads instruction + screenshot:** Once the voice card dismisses, the app uploads `instruction.txt` (UTF-8 plain text) to the session folder before `step-001.png` / `step-001.json`, includes `"instruction"` in `step-001.json`, and logs the instruction in `explore-log.json`.
5. **Fallback behavior (never crashes or hangs):**
   - **Cancel / Back:** Still starts the Explore session with no `instruction.txt` (so the agent observes and waits) and displays the toast `"Explore started without instruction"`.
   - **Permission denied / recognition unavailable / recognition errors (`ERROR_NO_MATCH`, `ERROR_SPEECH_TIMEOUT`, network, busy, audio, server):** Shows an explanatory toast and falls back to starting the Explore session without an instruction.
   - **Existing `EXPLORE` button:** Completely unchanged — starts an Explore session directly without voice capture or `instruction.txt`.
6. **`RECORD_AUDIO` permission rationale:** Declared in `AndroidManifest.xml` (alongside `<queries>` for `android.speech.RecognitionService` for Android 11+ package visibility) and requested at runtime only when you tap **ASK**. Audio is streamed solely to Android's system `SpeechRecognizer` for on-the-fly speech-to-text; no audio is recorded in the background, saved to disk, or uploaded to Google Drive.

### Drive File Protocol

Each session creates a unique subfolder inside your `"Agent Bridge"` folder so runs never overwrite each other:

```text
Agent Bridge/
└── explore/
    └── <YYYY-MM-DD-HHMM>/          (appends -02, -03, ... if started within the same minute)
        ├── instruction.txt          Optional UTF-8 voice transcript (ASK flow; uploaded before step-001)
        ├── step-001.png             Native-resolution PNG screenshot (uploaded first)
        ├── step-001.json            Step metadata (uploaded after PNG is ready; includes "instruction" if present)
        ├── step-001-action.json     Written by the external agent (polled every 10s)
        ├── step-002.png
        ├── step-002.json
        ├── step-002-action.json
        ├── ...
        └── explore-log.json         Uploaded at session end (also written locally after every step)
```

#### App -> Agent: `instruction.txt` *(optional, ASK flow only)*
When started via **ASK** with a recognized transcript, uploaded as `text/plain; charset=utf-8` to the session folder **before** `step-001.png` and `step-001.json` so the agent can read the user's goal immediately when `step-001.json` appears. Omitted when started via **EXPLORE** or when voice capture was cancelled/unavailable.

#### App -> Agent: `step-NNN.json`
Uploaded immediately after `step-NNN.png`:
```json
{
  "step": 1,
  "screen_w": 1080,
  "screen_h": 2400,
  "last_action": "start",
  "timestamp": "2026-12-22T05:30:00Z",
  "instruction": "Chop pad 1 into 4 blue slices"
}
```
- `step`: 1-based step counter (`NNN` is 3-digit zero-padded in filenames, e.g., `step-001.png`, `step-001.json`).
- `screen_w`, `screen_h`: native pixel dimensions of the captured screenshot.
- `last_action`: `"start"` on step 1, then `"tap <element>"`, `"long_press <element>"`, `"swipe <element>"`, `"back"`, `"global <global_action>"`, or `"batch <element>"` (appending `"(interrupted at <index>)"` if a batch stopped early) on subsequent steps.
- `timestamp`: ISO-8601 UTC timestamp.
- `instruction` *(optional, step 1 only)*: included on `step-001.json` when a voice transcript was captured via **ASK**; omitted otherwise and on subsequent steps.

#### Agent -> App: `step-NNN-action.json`
Polled every **10 seconds**. Supported `action` values are `"tap"`, `"long_press"`, `"swipe"`, `"back"`, `"global"`, `"batch"`, `"done"`, and `"stop"`:

- **`"tap"` / `"long_press"`**: requires normalized coordinates `x` and `y` in `[0.0, 1.0]`, mapped onto `(screen_w, screen_h)` and dispatched via `AccessibilityService.dispatchGesture()`.
- **`"swipe"`**: requires normalized start/end coordinates `x1`, `y1`, `x2`, `y2` in `[0.0, 1.0]` and optional `duration_ms` *(default `300`, clamped to `50..2000`)*. Dispatched via `AccessibilityService.dispatchGesture()` along a linear path from `(x1, y1)` to `(x2, y2)` over `duration_ms` — useful for scrolling, opening drawers, bottom-edge home swipes, or slower swipe-up recents gestures.
- **`"back"`**: executes `AccessibilityService.performGlobalAction(GLOBAL_ACTION_BACK)`.
- **`"global"`**: requires `"global_action"` set to one of `"home"`, `"recents"`, `"notifications"`, or `"quick_settings"`. Executed via `AccessibilityService.performGlobalAction()` (`GLOBAL_ACTION_HOME`, `GLOBAL_ACTION_RECENTS`, `GLOBAL_ACTION_NOTIFICATIONS`, `GLOBAL_ACTION_QUICK_SETTINGS`). Prefer `"global"` over edge swipes for reliable app switching.
- **`"batch"`**: executes a known sequence of actions without a screenshot round-trip between sub-steps. Requires `"steps"`: a non-empty JSON array of at most **50** sub-actions. Each entry in `steps` uses the same schema and validation as a top-level action (`tap`, `long_press`, `swipe`, `back`, `global`), except nested `"batch"`, `"done"`, and `"stop"` are not allowed. Steps run sequentially, honoring each sub-step's `delay_after_ms` *(default `800`, clamped to `0..30000`)*; top-level `delay_after_ms` on `"batch"` defaults to `0`. The **STOP** kill switch interrupts a running batch between steps. After the batch completes (or is interrupted), the app captures and uploads the next screenshot (`step-(NNN+1).png` + `step-(NNN+1).json`) so the agent can verify the result.
- **`"done"`**: ends the session normally and uploads `explore-log.json`.
- **`"stop"`**: ends the session immediately and uploads `explore-log.json`.

Common optional fields on any action:
- `element` *(optional)*: semantic label logged and echoed into the next step's `last_action` (for `tap`, `long_press`, `swipe`, and `batch`).
- `reason` *(optional)*: free text from the agent, recorded in `explore-log.json`.
- `delay_after_ms` *(optional, default `800` for single actions and batch sub-steps, `0` for top-level `batch`, clamped to `0..30000`)*: wait duration after executing the action before the next sub-step or before capturing `step-(NNN+1)`.

**Examples**

Tap a button:
```json
{
  "action": "tap",
  "x": 0.50,
  "y": 0.82,
  "element": "edit_btn",
  "reason": "Open sample editor to map toolbar layout",
  "delay_after_ms": 800
}
```

Swipe (scroll down a list or swipe up from the bottom edge):
```json
{
  "action": "swipe",
  "x1": 0.50,
  "y1": 0.85,
  "x2": 0.50,
  "y2": 0.25,
  "duration_ms": 300,
  "element": "scroll_list",
  "reason": "Scroll down to reveal more settings",
  "delay_after_ms": 800
}
```

Global system action (reliable app switching via Recents or Home):
```json
{
  "action": "global",
  "global_action": "recents",
  "reason": "Open recent apps switcher to switch to another app",
  "delay_after_ms": 1000
}
```

```json
{
  "action": "global",
  "global_action": "home",
  "reason": "Return to Android home screen",
  "delay_after_ms": 1000
}
```

Batch (execute a known multi-step sequence, then upload one verification screenshot):
```json
{
  "action": "batch",
  "element": "open_waveform_and_home",
  "reason": "Open edit waveform menu then return to home screen",
  "steps": [
    {"action": "tap", "x": 0.85, "y": 0.425, "element": "edit_btn", "delay_after_ms": 500},
    {"action": "tap", "x": 0.852, "y": 0.12, "element": "waveform_menu_btn", "delay_after_ms": 500},
    {"action": "global", "global_action": "home", "delay_after_ms": 1000}
  ]
}
```

#### Audit Log: `explore-log.json`
Written atomically after every step to `/data/data/com.koalamacrobar/files/explore-log.json` and uploaded to `explore/<YYYY-MM-DD-HHMM>/explore-log.json` when the session ends — recording the session-level `instruction` (the spoken transcript string, or `null` if started without an instruction), every step (`step`, `action`, `element`, `reason`, `x`, `y`, `x1`, `y1`, `x2`, `y2`, `duration_ms`, `global_action`, `screen_w`, `screen_h`, `timestamp`, `status`), and the end reason even if Drive fails midway. For `"batch"` steps, the log entry also includes `sub_actions` (the ordered list of executed sub-actions with their 0-based `index`, parameters, `delay_after_ms`, `timestamp`, and `status`), `interrupted` (`true`/`false`), and `interrupted_at_index` when interrupted.

### Safety Caps & Reliability
- **Maximum steps:** `200` steps per session (each `batch` counts as 1 step).
- **Maximum executed actions:** `1000` executed actions across the session (single actions count as 1; each executed sub-action in a `batch` counts as 1; max `50` steps per `batch`).
- **Maximum duration:** `4 hours` per session (checked between steps, between batch sub-actions, during uploads, and on every poll).
- **Poll timeout:** `30 minutes` per step — if no `step-NNN-action.json` appears within 30 minutes, the session ends and logs the timeout reason.
- **Keep-awake & foreground service:** Runs inside `ExploreForegroundService` (`specialUse`) with a `PARTIAL_WAKE_LOCK` (bounded by the 4-hour cap) and `FLAG_KEEP_SCREEN_ON` on the persistent Explore banner.
- **Transient error resilience:** Network drops, HTTP 429/5xx Drive errors, and hourly OAuth token expirations (HTTP 401) are retried automatically with exponential backoff and token refresh so temporary blips do not abort overnight sessions.

---

## Using Calibration Mode & `macros.json`

1. Open **Koala Sampler** (or any target app) with the floating pill visible.
2. Tap **`CAL`** on the floating pill to enter **Calibration Mode**.
3. Use `◀` / `▶` on the top HUD to pick a target (starts with `edit_btn`, `tools_btn`, `auto_chop_btn`, `slices_4`, `color_blue`, `loop_toggle`), or tap **`+`** to add a custom target name.
4. When the HUD button is blue (**Armed**), tap directly on the target button on screen. Coordinates `(x, y)` are captured and written immediately to `macros.json`.
5. To open a submenu inside Koala Sampler before capturing the next button (for example, opening **Edit -> Tools -> Auto-Chop**), tap **Navigate App (Passthrough)**, tap normally in Koala Sampler, then tap **Arm Tap Capture** and capture the button.
6. Tap **Done** to return to the floating pill, then tap **4S Blue** to run the **4-Slice Blue Loop** macro!

### `macros.json` Format

Located on-device at `/data/data/com.koalamacrobar/files/macros.json`:

```json
{
  "targets": {
    "edit_btn": { "x": 180, "y": 2100 },
    "tools_btn": { "x": 900, "y": 2100 },
    "auto_chop_btn": { "x": 540, "y": 1460 },
    "slices_4": { "x": 360, "y": 1220 },
    "color_blue": { "x": 720, "y": 1640 },
    "loop_toggle": { "x": 540, "y": 1920 }
  },
  "macros": [
    {
      "id": "4_slice_blue_loop",
      "name": "4-Slice Blue Loop",
      "short_label": "4S Blue",
      "steps": [
        { "target": "edit_btn", "delay_ms": 350 },
        { "target": "tools_btn", "delay_ms": 300 },
        { "target": "auto_chop_btn", "delay_ms": 350 },
        { "target": "slices_4", "delay_ms": 300 },
        { "target": "color_blue", "delay_ms": 250 },
        { "target": "loop_toggle", "delay_ms": 150 }
      ]
    }
  ]
}
```

- `delay_ms`: milliseconds to wait after each tap before executing the next step.
- `tap_duration_ms` *(optional, default `50`)*: hold duration of the tap gesture in milliseconds.
- `x` / `y` *(optional on a step)*: inline pixel coordinates that override a named `target`.
