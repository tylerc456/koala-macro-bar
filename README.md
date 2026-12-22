# Koala Macro Bar

A minimal Android 14+ (API 34+, no root) Kotlin app that renders a compact always-on-top floating vertical macro toolbar over other apps (such as Koala Sampler), executes ordered tap sequences via `AccessibilityService.dispatchGesture()`, and includes a live Calibration Mode overlay for capturing exact `(x, y)` screen coordinates into a local `macros.json` file.

---

## Features

1. **Floating Overlay Service (`SYSTEM_ALERT_WINDOW`)**
   - Compact vertical pill (`FloatingOverlayService`) running as an Android 14+ `specialUse` foreground service.
   - Drag handle (`≡`) with screen-bound clamping, accessibility status indicator dot, dynamic macro buttons loaded from `macros.json`, instant red **STOP** button, **CAL** shortcut, and **Minimize** (`—`) toggle that collapses into a draggable `K` bubble.
2. **Accessibility Gesture Runner (`MacroAccessibilityService`)**
   - Runs ordered tap sequences via `AccessibilityService.dispatchGesture()` with per-step `delay_ms` (and optional `tap_duration_ms`).
   - Instant cancellation: pressing **STOP** on the overlay immediately cancels any in-progress gesture or delay.
   - Configured with `android:canRetrieveWindowContent="false"` (gesture dispatch only; does not read screen content).
3. **Calibration Mode Overlay (`CalibrationOverlayController` + `CalibrationCaptureView`)**
   - Fullscreen edge-to-edge coordinate capture layer (`event.rawX`, `event.rawY` aligned 1:1 with `dispatchGesture`).
   - Cycle through named targets (`edit_btn`, `tools_btn`, `auto_chop_btn`, `slices_4`, `color_blue`, `loop_toggle`), add new named targets (`+`), and toggle **Navigate App (Passthrough)** vs **Arm Tap Capture** so you can open nested app submenus between captures.
   - Every captured tap is saved atomically to `macros.json`.
4. **Pre-populated `4-Slice Blue Loop` Macro**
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
│       └── test/java/com/koalamacrobar/data/MacroJsonCodecTest.kt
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

*(Optional)* Build a release APK (unsigned unless you configure a signing config in `app/build.gradle.kts`):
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
Android 14+ aggressively freezes background services unless exempted, which can kill the floating overlay or Accessibility Service during a session:
- Tap **3. Battery Optimization Exemption -> Exempt** in the app and choose **Allow**, OR go to:
  **Settings -> Apps -> Koala Macro Bar -> App battery usage -> Unrestricted**.

### 4. Allow Notifications (Recommended)
- Tap **4. Notifications -> Allow** so Android displays the low-priority foreground service notification (which also provides a quick **Close Bar** action).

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
