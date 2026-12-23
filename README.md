# Koala Macro Bar

A minimal Android 14+ (API 34+, no root) Kotlin app that renders a compact always-on-top floating vertical macro toolbar over other apps (such as Koala Sampler), executes ordered tap sequences via `AccessibilityService.dispatchGesture()`, and includes a live Calibration Mode overlay for capturing exact `(x, y)` screen coordinates into a local `macros.json` file.

---

## Features

1. **Floating Overlay Service (`SYSTEM_ALERT_WINDOW`)**
   - Compact vertical pill (`FloatingOverlayService`) running as an Android 14+ `specialUse` foreground service.
   - Drag handle (`≡`) with screen-bound clamping, accessibility status indicator dot, dynamic macro buttons loaded from `macros.json`, **ASK** (starts Explore Mode, opens the Muse chat app, and taps its composer microphone), **EXPLORE** trigger, instant red **STOP** button (kills macros and Explore sessions immediately), **CAL** shortcut, and **Minimize** (`—`) toggle that collapses into a draggable `K` bubble.
2. **Accessibility Gesture & Screenshot Runner (`MacroAccessibilityService`)**
   - Runs ordered tap sequences via `AccessibilityService.dispatchGesture()` with per-step `delay_ms` (and optional `tap_duration_ms`), plus `long_press`, `swipe`, `GLOBAL_ACTION_BACK`, and global system actions (`home`, `recents`, `notifications`, `quick_settings`) for Explore Mode.
   - Captures half-resolution JPEG screenshots via `AccessibilityService.takeScreenshot()` (Android 11+, no `MediaProjection`) when Explore Mode is active.
   - Instant cancellation: pressing **STOP** on the overlay immediately cancels any in-progress macro or Explore session.
   - Configured with `android:canRetrieveWindowContent="false"` (never reads window accessibility trees).
3. **Calibration Mode Overlay (`CalibrationOverlayController` + `CalibrationCaptureView`)**
   - Fullscreen edge-to-edge coordinate capture layer (`event.rawX`, `event.rawY` aligned 1:1 with `dispatchGesture`).
   - Cycle through named targets (`edit_btn`, `tools_btn`, `auto_chop_btn`, `slices_4`, `color_blue`, `loop_toggle`), add new named targets (`+`), and toggle **Navigate App (Passthrough)** vs **Arm Tap Capture** so you can open nested app submenus between captures.
   - Every captured tap is saved atomically to `macros.json`.
4. **Explore Mode (Google Drive Agent Bridge) & One-Tap "ASK" (Muse Mic) Flow**
   - Lets an external agent (such as Mark) autonomously explore or drive another app (e.g., Koala Sampler) via a shared Google Drive folder (`Agent Bridge/explore/<YYYY-MM-DD-HHMM>/`).
   - One-tap **ASK** button on the floating bar starts an Explore session, brings the **Muse** chat app to the foreground, and taps Muse's composer microphone button so you can speak your instruction (starting with `"Explore mode"`) and tap Send yourself in Muse — no `RECORD_AUDIO` permission, no on-device `SpeechRecognizer`, and no `instruction.txt`.
   - **Zero on-device vision APIs or API keys** — the phone only captures screenshots, uploads them, polls for JSON action instructions, and executes gestures.
   - Runs as a dedicated foreground service (`ExploreForegroundService`) with a WakeLock + `FLAG_KEEP_SCREEN_ON` overlay banner (`"Exploring - step N - tap STOP to end"`), retry/backoff on transient Drive/network errors, hard safety caps, and an auditable local + Drive `explore-log.json`.
5. **Pre-populated `4-Slice Blue` Macro & Editable `ask_muse` Settings**
   - Seeded from `app/src/main/assets/macros.json` into app internal storage (`filesDir/macros.json`) on first launch.
   - Editable directly in the app's built-in `macros.json` editor or via Calibration Mode (including `ask_muse` normalized coordinates and settle delays).
6. **Manual In-App Self-Update (GitHub Releases)**
   - Dashboard **App Update** card displays the currently installed version/build and a manual **UPDATE** button (no automatic background checks or downloads).
   - Queries GitHub Releases (`tylerc456/koala-macro-bar`), downloads `app-debug.apk` with live progress, handles the `REQUEST_INSTALL_PACKAGES` permission prompt, and opens Android's system package installer via `FileProvider` so updates install in place with the same signing key.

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
│       │   │   │   ├── AndroidAskMuseGateway.kt
│       │   │   │   ├── AskMuseSequenceRunner.kt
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
│       │   │   ├── service/
│       │   │   │   ├── MacroAccessibilityService.kt
│       │   │   │   └── MacroExecutionBridge.kt
│       │   │   └── update/
│       │   │       ├── AppUpdater.kt
│       │   │       └── UpdateReleaseParser.kt
│       │   └── res/
│       │       ├── drawable/
│       │       ├── layout/
│       │       ├── mipmap-anydpi-v26/
│       │       ├── values/
│       │       └── xml/
│       │           ├── accessibility_service_config.xml
│       │           └── file_provider_paths.xml
│       └── test/java/com/koalamacrobar/
│           ├── data/MacroJsonCodecTest.kt
│           ├── explore/
│           │   ├── AskMuseSequenceRunnerTest.kt
│           │   ├── DriveBridgeClientTest.kt
│           │   ├── ExploreJsonCodecTest.kt
│           │   └── ExploreSessionRunnerTest.kt
│           └── update/
│               └── UpdateReleaseParserTest.kt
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

## Self-Update & CI Release Flow

### Automated GitHub Releases on `main`
Every push to `main` runs `.github/workflows/build-debug-apk.yml`:
1. **`build-debug-apk` job (`permissions: contents: read`):**
   - Runs unit tests (`./gradlew testDebugUnitTest`).
   - Passes `CI_BUILD_NUMBER=${{ github.run_number }}` and `CI_COMMIT_SHA=${{ github.sha }}` to `./gradlew assembleDebug`, which embeds the run number into `versionCode` and `BuildConfig.BUILD_NUMBER` (local builds default to `BUILD_NUMBER = 0` and `versionCode = 1`).
   - Signs the APK with the persistent debug keystore secrets, prints the signing certificate SHA-1/SHA-256 fingerprints, and uploads `app-debug-apk` as a workflow artifact.
2. **`publish-release` job (`permissions: contents: write`, `push` to `main` only — skipped on pull requests):**
   - Downloads the built `app-debug.apk` artifact and publishes a GitHub Release tagged `build-<run_number>` with `app-debug.apk` attached, including the run number and commit SHA in the release title and notes.

### Updating on Your Phone
Self-updates are strictly manual — the app never auto-checks on startup and never auto-downloads in the background.

1. Open **Koala Macro Bar** on your phone. The **App Update** card near the top of the dashboard displays the currently installed version (e.g., `Installed: v1.0.0 (build 24 · 8067f59)` or `Installed: v1.0.0 (local build 0)`).
2. Tap **UPDATE**:
   - The app queries `https://api.github.com/repos/tylerc456/koala-macro-bar/releases/latest` (public repo, no auth token) and compares the release's `build-<run_number>` tag against the installed `BuildConfig.BUILD_NUMBER`.
   - If the installed build is already current, the app toasts **`Already on latest build`**.
   - If a newer build is available, the app downloads `app-debug.apk` into app-specific cache storage (`cacheDir/updates/`) with a live progress bar.
3. **One-time permission (`REQUEST_INSTALL_PACKAGES`):**
   - If **Install unknown apps** is not yet allowed for Koala Macro Bar, the app shows a toast and opens Android's **Install unknown apps** settings screen for this app. Toggle **Allow from this source** ON and navigate back — the installer opens automatically for the downloaded APK.
4. **Confirm Install:**
   - Android displays its system package installer prompt via `FileProvider`. Tap **Install** once to upgrade in place.
   - Because CI builds are signed with the same persistent debug keystore, in-place upgrades preserve your accessibility/overlay permissions, Drive sign-in, and `macros.json`.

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
1. Captures a half-resolution JPEG screenshot via `AccessibilityService.takeScreenshot()` (no `MediaProjection` prompt).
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
   - The **ASK** button on the floating macro bar to start Explore Mode, bring **Muse** to the foreground, and open Muse's composer microphone (see **ASK (Explore + Muse Microphone Flow)** below),
   - The **EXPLORE** button on the floating macro bar for a standard session without switching apps, OR
   - The **Start Explore Mode** button on the main dashboard (confirm the test-project safety prompt and switch to the target app).
3. While active, a persistent top overlay banner displays:
   `Exploring - step N - tap STOP to end`
4. **Instant Kill Switch:** Tap **STOP** on the persistent banner, **STOP** on the floating macro bar, **STOP Explore** in the ongoing notification, or **Stop Explore Mode** in the dashboard to end the session immediately (including interrupting the Muse launch sequence or a running `batch` between steps).

### ASK (Explore + Muse Microphone Flow)
Tapping **ASK** on the floating macro bar runs a fixed internal sequence so you can dictate your Explore Mode request directly inside the **Muse** chat app:
1. **Starts Explore Mode immediately:** Activates `ExploreForegroundService`, WakeLock, persistent top banner, **STOP** kill switch, hard safety caps, and Drive folder setup (`Agent Bridge/explore/<YYYY-MM-DD-HHMM>/`).
2. **Brings Muse to the foreground:**
   - First resolves a launcher intent for an app labeled `"Muse"` (or uses an optional explicit `ask_muse.package_name` override from `macros.json`) and launches it directly.
   - If Muse cannot be resolved or launched by package name, falls back via the existing `AccessibilityService`: dispatches `GLOBAL_ACTION_HOME`, waits `1200ms`, and taps normalized `(0.314, 0.72)` (the Muse icon on the home screen).
3. **Waits for Muse to settle & taps the microphone:** Waits `1500ms` for Muse to settle, then dispatches an accessibility tap on the Muse chat composer microphone at normalized `(0.895, 0.878)` (assuming the soft keyboard is closed).
4. **Hands control to you:** Stops the internal sequence there — speak your instruction (starting with `"Explore mode"`) and tap Send in Muse yourself. The Explore session stays active, captures `step-001.jpg` / `step-001.json`, and polls Drive for agent actions as usual.
5. **Non-consuming & resilient:**
   - The Muse launch and mic tap are a fixed internal sequence — they do **not** consume Explore steps, do **not** wait for action files, and do **not** upload `instruction.txt`.
   - If bringing Muse to the foreground or tapping the mic fails, the app displays a toast explaining what failed and **still keeps the Explore session running**.
   - **Editable coordinates & timings:** Normalized `home_icon` `(0.314, 0.72)`, `mic_button` `(0.895, 0.878)`, `app_label`, optional `package_name`, and settle delays (`home_settle_delay_ms`, `app_settle_delay_ms`) are editable under `"ask_muse"` in `macros.json` (see `macros.json` Format below).
   - **Soft keyboard note:** Because `MacroAccessibilityService` keeps `android:canRetrieveWindowContent="false"` and Android hides another app's IME `WindowInsets` from non-focusable overlay windows, the app does not guess with a blind Back action; if Muse reopens with the keyboard already open, dismiss the keyboard or tap the raised mic manually.

### Drive File Protocol

Each session creates a unique subfolder inside your `"Agent Bridge"` folder so runs never overwrite each other:

```text
Agent Bridge/
└── explore/
    └── <YYYY-MM-DD-HHMM>/          (appends -02, -03, ... if started within the same minute)
        ├── step-001.jpg             Half-resolution JPEG screenshot (uploaded first)
        ├── step-001.json            Step metadata (uploaded after JPEG is ready)
        ├── step-001-action.json     Written by the external agent (polled every 2s)
        ├── step-002.jpg
        ├── step-002.json
        ├── step-002-action.json
        ├── ...
        └── explore-log.json         Uploaded at session end (also written locally after every step)
```

#### App -> Agent: `step-NNN.json`
Uploaded immediately after `step-NNN.jpg`:
```json
{
  "step": 1,
  "screen_w": 1080,
  "screen_h": 2340,
  "last_action": "start",
  "timestamp": "2026-12-22T05:30:00Z"
}
```
- `step`: 1-based step counter (`NNN` is 3-digit zero-padded in filenames, e.g., `step-001.jpg`, `step-001.json`).
- `screen_w`, `screen_h`: native pixel dimensions of the captured screenshot.
- `last_action`: `"start"` on step 1, then `"tap <element>"`, `"long_press <element>"`, `"swipe <element>"`, `"back"`, `"global <global_action>"`, or `"batch <element>"` (appending `"(interrupted at <index>)"` if a batch stopped early) on subsequent steps.
- `timestamp`: ISO-8601 UTC timestamp.

#### Agent -> App: `step-NNN-action.json`
Polled every **10 seconds**. Supported `action` values are `"tap"`, `"long_press"`, `"swipe"`, `"back"`, `"global"`, `"batch"`, `"done"`, and `"stop"`:

- **`"tap"` / `"long_press"`**: requires normalized coordinates `x` and `y` in `[0.0, 1.0]`, mapped onto `(screen_w, screen_h)` and dispatched via `AccessibilityService.dispatchGesture()`.
- **`"swipe"`**: requires normalized start/end coordinates `x1`, `y1`, `x2`, `y2` in `[0.0, 1.0]` and optional `duration_ms` *(default `300`, clamped to `50..2000`)*. Dispatched via `AccessibilityService.dispatchGesture()` along a linear path from `(x1, y1)` to `(x2, y2)` over `duration_ms` — useful for scrolling, opening drawers, bottom-edge home swipes, or slower swipe-up recents gestures.
- **`"back"`**: executes `AccessibilityService.performGlobalAction(GLOBAL_ACTION_BACK)`.
- **`"global"`**: requires `"global_action"` set to one of `"home"`, `"recents"`, `"notifications"`, or `"quick_settings"`. Executed via `AccessibilityService.performGlobalAction()` (`GLOBAL_ACTION_HOME`, `GLOBAL_ACTION_RECENTS`, `GLOBAL_ACTION_NOTIFICATIONS`, `GLOBAL_ACTION_QUICK_SETTINGS`). Prefer `"global"` over edge swipes for reliable app switching.
- **`"batch"`**: executes a known sequence of actions without a screenshot round-trip between sub-steps. Requires `"steps"`: a non-empty JSON array of at most **50** sub-actions. Each entry in `steps` uses the same schema and validation as a top-level action (`tap`, `long_press`, `swipe`, `back`, `global`), except nested `"batch"`, `"done"`, and `"stop"` are not allowed. Steps run sequentially, honoring each sub-step's `delay_after_ms` *(default `800`, clamped to `0..30000`)*; top-level `delay_after_ms` on `"batch"` defaults to `0`. The **STOP** kill switch interrupts a running batch between steps. After the batch completes (or is interrupted), the app captures and uploads the next screenshot (`step-(NNN+1).jpg` + `step-(NNN+1).json`) so the agent can verify the result.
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
Written atomically after every step to `/data/data/com.koalamacrobar/files/explore-log.json` and uploaded to `explore/<YYYY-MM-DD-HHMM>/explore-log.json` when the session ends — recording every step (`step`, `action`, `element`, `reason`, `x`, `y`, `x1`, `y1`, `x2`, `y2`, `duration_ms`, `global_action`, `screen_w`, `screen_h`, `timestamp`, `status`), and the end reason even if Drive fails midway. For `"batch"` steps, the log entry also includes `sub_actions` (the ordered list of executed sub-actions with their 0-based `index`, parameters, `delay_after_ms`, `timestamp`, and `status`), `interrupted` (`true`/`false`), and `interrupted_at_index` when interrupted.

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
6. Tap **Done** to return to the floating pill, then tap **4S Blue** to run the **4-Slice Blue** macro!

### `macros.json` Format

Located on-device at `/data/data/com.koalamacrobar/files/macros.json`:

```json
{
  "ask_muse": {
    "app_label": "Muse",
    "home_icon": { "x": 0.314, "y": 0.72 },
    "mic_button": { "x": 0.895, "y": 0.878 },
    "home_settle_delay_ms": 1200,
    "app_settle_delay_ms": 1500
  },
  "targets": {
    "edit_btn": { "x": 918, "y": 994 },
    "waveform_menu_btn": { "x": 920, "y": 281 },
    "auto_chop_menu_item": { "x": 846, "y": 870 },
    "autochop_equal_tab": { "x": 531, "y": 817 },
    "chops_slider_4": { "x": 238, "y": 931 },
    "autochop_chop_btn": { "x": 683, "y": 1622 },
    "color_menu_item": { "x": 846, "y": 466 },
    "color_blue": { "x": 540, "y": 980 },
    "loop_toggle": { "x": 702, "y": 854 }
  },
  "macros": [
    {
      "id": "4_slice_blue",
      "name": "4-Slice Blue",
      "short_label": "4S Blue",
      "steps": [
        { "target": "edit_btn", "delay_ms": 500 },
        { "target": "waveform_menu_btn", "delay_ms": 500 }
      ]
    }
  ]
}
```

- `ask_muse` *(optional)*: editable settings for the **ASK** button sequence:
  - `app_label` *(default `"Muse"`)*: launcher label matched when resolving the Muse app package at runtime.
  - `package_name` *(optional)*: explicit Android package name override to launch directly instead of matching by label.
  - `home_icon` *(normalized `[0.0, 1.0]`, default `{ "x": 0.314, "y": 0.72 }`)*: fallback home-screen icon tap coordinates if Muse cannot be launched by package name.
  - `mic_button` *(normalized `[0.0, 1.0]`, default `{ "x": 0.895, "y": 0.878 }`)*: Muse chat composer microphone coordinates (assuming the soft keyboard is closed).
  - `home_settle_delay_ms` *(default `1200`)* and `app_settle_delay_ms` *(default `1500`)*: wait durations in milliseconds.
- `delay_ms`: milliseconds to wait after each tap before executing the next step.
- `tap_duration_ms` *(optional, default `50`)*: hold duration of the tap gesture in milliseconds.
- `x` / `y` *(optional on a step)*: inline pixel coordinates that override a named `target`.

Verified UI procedure documentation that Mark reads before driving Explore Mode, updated whenever a new procedure is verified: see [docs/procedures/](docs/procedures/).

---

## Floating INSTRUCTIONS Pad Overlay

Macro Bar renders as a single draggable Koala-styled sample pad floating over **Bank A top-left (pad 0)** instead of a multi-button pill. All previous pill commands remain one long-press away via the pad's long-press menu or the main Macro Bar app.

### Pad State Machine

| State | Visual | Tap Action |
|---|---|---|
| **INSTRUCTIONS (Idle)** | Yellow rounded Koala pad, subtle pulse, waveform silhouette, `INSTRUCTIONS` label (supports semi-transparent idle option) | Runs pre-record sync (downloads latest songs + uploads pending instructions), then starts voice recording |
| **SYNCING (Pre-record)** | Blue syncing pad with animated shimmer waveform | Single-flight (ignored while syncing) |
| **RECORDING** | Red Koala recording pad, live scrolling waveform from mic amplitude, compact elapsed timer (`m:ss`), `REC • STOP` label | Stops recording and uploads instructions audio to Drive (also auto-stops at 2:00 cap) |
| **UPLOADING** | Indigo pad with animated waveform, `UPLOADING…` label | Single-flight |
| **MARK WORKING** | Deep purple animated pad, `MARK WORKING` label; Explore polling may run so Mark can drive if needed | Checks Drive immediately for Mark's updated song |
| **READY** | Bright emerald pad with glowing pulsing border, `READY - TAP TO SYNC` label | Does **not** record: stops Explore polling, runs song sync + Koala auto-reload, then returns to `INSTRUCTIONS` idle |
| **ERROR** | Distinct burnt-orange pad, `ERROR • TAP` label | Opens error detail & retry sheet (preserving any local recording on upload failures, plus optional "Record Anyway" if pre-record sync is blocked) |

### Dual-Destination Instructions Upload

When you stop recording on the floating pad, `InstructionsPadUploader` uploads to **both** Drive destinations before removing the local audio file:
1. **Explore session bundle** (`Agent Bridge/explore/<yyyy-MM-dd-HHmm>/`): `prompt.m4a`, `ask.json`, and best-effort `step-001.jpg` / `step-001.json` (reusing `VoiceAskUploader`, hiding the pad briefly during screenshot capture).
2. **Instructions inbox copy** (`Agent Bridge/instructions-inbox/`): `instructions-pad-<yyyyMMdd-HHmmss>.m4a` plus matching `.json` metadata (`source: "instructions_pad"`, `upload_kind: "m4a"`, `audio_md5`, `duration_ms`, `explore_session`, `device`, `app_version`).

Partial progress is tracked in `InstructionsPadUploadState` so retries never duplicate Explore session folders or already-uploaded inbox files.

### Battery-Sane Ready Detection
- Drive song metadata in Agent Bridge root is polled every **45 seconds** **only** while the pad is in `MARK WORKING` state (zero Drive polling in `Idle`, `Ready`, or `Error`).
- Returning to Koala Sampler (`onKoalaForegrounded`) triggers an immediate debounced (5s min interval) Drive check while in `MARK WORKING`.
- Tapping the pad while in `MARK WORKING` runs an on-demand Drive check immediately.
- `DriveReadyDetector` compares current Drive `.koala` files against both local `SyncedSongRecord`s and the Drive snapshot taken on entering `MARK WORKING`, so unchanged/skipped songs never false-trigger `READY`.

### Long-Press Menu
Long-press the floating pad in any state to open the non-focusable overlay menu without leaving Koala:
- **SYNC NOW** — manual song sync (+ auto-reload if enabled)
- **ASK (VOICE)** — standalone Voice ASK overlay recorder (or legacy Muse ASK)
- **EXPLORE / STOP EXPLORE** — start or stop Explore Mode
- **STOP** — stop active pad flow, recording, auto-reload, Explore, or macro
- **Auto-reload in Koala: ON/OFF** — toggles post-sync Koala auto-reload
- **Semi-transparent when idle: ON/OFF** — dims idle pad to ~52% alpha so it stays unobtrusive
- **Reset pad position** — snaps pad back to Bank A top-left default slot
- **Calibration Mode**, **Open Macro Bar App**, **Close Floating Pad**, and any visible custom macros

### Pad 0 Extractor Fallback & Halo `bg.png` Writer
- **Pad 0 fallback (`KoalaInstructionsExtractor`)**: when a `.koala` song has no pad explicitly labeled `INSTRUCTIONS`, the extractor falls back to Bank A pad 0 (`pad: 0`) if it is unnamed or its sample metadata has `source: "Recorded"`.
- **Halo `bg.png` writer (`KoalaHaloBgWriter`)**: writes a verified `bg.png` with a Koala-yellow Bank A pad 0 halo into the granted Koala SAF root directory (accessible via **Write Halo bg.png** in the Koala Sync card).

### Manual Verification Checklist (`feat/instructions-pad-overlay`)
1. **Default placement & drag persistence**:
   - [ ] Start Floating Bar from Macro Bar app and open Koala Sampler.
   - [ ] Verify yellow rounded `INSTRUCTIONS` pad overlays Bank A top-left (pad 0) with waveform area and subtle pulse.
   - [ ] Drag pad to another spot, stop/restart overlay, verify position persisted.
   - [ ] Long-press pad -> **Reset pad position** -> verify pad snaps back to Bank A top-left.
   - [ ] Long-press pad -> toggle **Semi-transparent when idle** -> verify pad dims while idle and returns to full opacity when active.
2. **Full end-to-end loop**:
   - [ ] Tap `INSTRUCTIONS` pad -> verify pre-record sync runs, then pad turns red (`REC • STOP`) with elapsed timer and live waveform reacting to voice/hum.
   - [ ] Tap red pad to stop -> verify `UPLOADING…` then `MARK WORKING` animated state, and verify both `explore/<session>/prompt.m4a` + `ask.json` and `instructions-inbox/instructions-pad-*.{m4a,json}` appear in Drive.
   - [ ] Publish a new or updated `.koala` file in Agent Bridge root (Mark's output).
   - [ ] Wait for periodic poll (<=45s) OR switch back to Koala OR tap `MARK WORKING` pad -> verify pad transitions to bright glowing `READY - TAP TO SYNC`.
   - [ ] Tap glowing `READY` pad -> verify it does **NOT** start recording; instead runs sync download + Koala auto-reload and returns to yellow `INSTRUCTIONS` idle.
3. **Long-press menu & error handling**:
   - [ ] Long-press menu works in Idle, Working, Ready, and Error states; test `SYNC NOW`, `ASK (VOICE)`, `EXPLORE`, `STOP`, `Auto-reload` toggle, and `Open Macro Bar App`.
   - [ ] Trigger an error (e.g. airplane mode during upload) -> verify distinct `ERROR • TAP` pad color, tap shows detail & Retry, local audio is preserved, and Retry succeeds once network returns.
4. **Halo `bg.png` & pad 0 extraction**:
   - [ ] Tap **Write Halo bg.png** in Macro Bar app -> verify `bg.png` written cleanly to Koala root.
   - [ ] Record audio directly onto unnamed Bank A pad 0 in a test `.koala` song -> run sync -> verify audio is extracted and uploaded to `instructions-inbox`.

### Canonical Song Hot-Swap Overwrite (`fix/canonical-hot-swap`)
- Tracked Mark-published canonical songs (downloaded from Agent Bridge) are replaced in place even if modified locally, **after** uploading `INSTRUCTIONS` pad audio (upload-first ordering).
- Local edits beyond the `INSTRUCTIONS` pad (or un-uploaded `INSTRUCTIONS` audio if upload fails) are preserved in a timestamped backup `<Song>-backup-YYYYMMDD-HHMM.koala` in Koala's `songs` folder and reported in the sync status overlay.
- Foreign songs not tracked as Mark-published are never overwritten, Drive duplicate filenames pick the newest `modifiedTime` and ignore older copies, and the status overlay lists per-song outcomes and reasons with no silent skips.
- See [docs/canonical-hot-swap.md](docs/canonical-hot-swap.md) for the documented pad preservation design choice and full manual verification checklist without deleting the song in Koala's LOAD menu.

