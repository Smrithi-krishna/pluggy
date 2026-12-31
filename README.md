# VoltBuddy

VoltBuddy brings an Android phone and Windows laptop battery status together over a local Wi-Fi network. **Pluggy** is the same small, supportive battery companion on both screens: it celebrates a full charge and gives a gentle low-battery nudge without adding another cloud account or paid service.

## What it does

- Streams the Android battery percentage and charging state to a Windows FastAPI backend.
- Samples the Windows battery through `psutil` and streams both readings to the dashboard and Android app.
- Raises one low-battery alert per crossing, and a full-charge alert when a device is charging at its configured full threshold.
- Saves alert state, preferences, readings, and two-minute snoozes in local SQLite. Reminders re-check the last known battery condition before firing.
- Synchronizes thresholds, notification/sound preferences, interaction intensity, alerts, and actions between connected apps.
- Provides original lightweight Pluggy artwork, five expressions, optional system/browser speech, and manual controls.
- Keeps all battery and reminder logic independent of speech services.

This is a local-network prototype; it does not use cloud infrastructure, paid APIs, or an AI model.

## Repository layout

```text
backend/       FastAPI HTTP/WebSocket server, battery monitor, SQLite alert service, tests
android/       Native Kotlin Android app and matching Canvas-drawn Pluggy
frontend/      React + Vite dashboard and matching animated SVG Pluggy
docs/          Screenshots and demo material
```

## Architecture and data flow

```mermaid
flowchart LR
    A[Android battery APIs] -->|authenticated WebSocket| B[Windows FastAPI backend]
    W[Windows psutil monitor] --> B
    B -->|WebSocket state broadcast| D[React + Vite dashboard]
    B -->|WebSocket state broadcast| AUI[Android VoltBuddy UI]
    D -->|authenticated HTTP actions and preferences| B
    AUI -->|authenticated WebSocket actions and battery readings| B
    B <-->|local SQLite| DB[(settings, readings, alerts, reminders)]
```

```mermaid
sequenceDiagram
    participant Phone as Android phone
    participant API as Windows FastAPI
    participant DB as Local SQLite
    participant UI as Dashboard / Android UI
    Phone->>API: Battery percentage + charging state
    API->>DB: Store reading; evaluate threshold crossing
    API-->>UI: Broadcast device state and Pluggy alert
    UI->>API: Snooze, dismiss, remind, or update settings
    API->>DB: Persist interaction/preferences
    Note over API,DB: A snooze is due in 120 seconds; the latest reading is checked again
    API-->>UI: Broadcast reminder if the condition still applies
```

The backend exposes `/health` as a basic readiness check. `/api/status`, settings/actions, and both WebSockets require a pairing token. The dashboard obtains the token from the backend's loopback-only endpoint when it is opened on the Windows host. Android uses the token printed by the backend at startup.

For Milestone 2 clients, the backend retains the prior `/api/buddy/*` routes and a `buddy` status alias; all current UI labels and requests use Pluggy.

## Requirements

- Windows 10/11, Python 3.10+ (Python 3.12 recommended), and Node.js 20+
- Android Studio with a compatible Android SDK and JDK (the project uses Android Gradle Plugin 8.7.3 / Kotlin 2.0.21)
- Android phone and Windows laptop on the same trusted Wi-Fi network, with client-to-client traffic allowed
- Windows Firewall access to TCP port 8000 on that private network

Dependencies are free. The dashboard and backend run on the Windows laptop; only Android Studio/SDK is needed to build/install the phone app.

## Start the Windows backend

From the project root in PowerShell:

```powershell
py -3.12 -m venv .venv
.\.venv\Scripts\Activate.ps1
python -m pip install -r backend\requirements.txt
python -m uvicorn backend.app.main:app --host 0.0.0.0 --port 8000
```

Open `http://localhost:8000/api/pairing-token` in a browser on the backend laptop to retrieve the **VoltBuddy pairing token**, then enter it in the Android app. Treat it as a password: do not paste it into a public chat, screenshot, issue, or repository. It is generated once and saved beside the SQLite database so it remains stable across restarts. To supply your own stable token, set `VOLTBUDDY_PAIRING_TOKEN` to a random value of at least 32 characters before starting the backend. Do not commit the value. The pairing-token endpoint only serves loopback requests with a local Host and Origin.

Find the laptop's current Wi-Fi IPv4 address with `ipconfig`. The phone needs that address (not `localhost`) in its connection field; do not hardcode it in source. Allow the Python process or port 8000 through Windows Firewall only on a trusted private network.

- Health check: `http://localhost:8000/health`
- Authenticated status API: `http://localhost:8000/api/status`
- Pluggy settings: `PUT /api/pluggy/settings`
- Pluggy action: `POST /api/pluggy/action`
- Android WebSocket: `ws://<CURRENT-LAPTOP-IP>:8000/ws/android`
- Dashboard WebSocket: `ws://localhost:8000/ws/dashboard`

The HTTP status endpoint and settings/action routes require `Authorization: Bearer <pairing-token>`. The WebSocket endpoints also require the token. `/health` deliberately returns only basic readiness information.

## Start the dashboard

In another PowerShell window:

```powershell
cd frontend
npm install
npm run dev -- --host 0.0.0.0
```

Open the Vite URL (normally `http://localhost:5173`) **in a browser on the Windows host**. The app fetches its token through the local-only pairing endpoint. No token should be embedded in the frontend build.

## Install and pair Android

1. Open `android` in Android Studio and let Gradle sync.
2. Select a phone/emulator and run the `app` configuration. For a physical device, enable USB debugging or install an APK built from Android Studio.
3. Keep the phone and laptop on the same Wi-Fi. Enter the laptop's current Wi-Fi IPv4 address and the pairing token printed by the backend, then tap **Connect**.
4. Android reads battery state through `ACTION_BATTERY_CHANGED`; no battery-reading runtime permission is needed. Android 13+ asks for notification permission only after the user enables notifications.
5. The app sends its current reading on connect and on Android battery-change broadcasts. While connected it also sends a heartbeat every 30 seconds so the backend knows the connection is alive. Heartbeats carry no battery data and do not change the reading time. **Send test update** sends the current reading immediately.
6. If the connection drops, verify the address, backend, firewall, and router client isolation. The Android app and dashboard retry after network interruptions.

`psutil` may report no battery on a desktop or unsupported laptop. In that case the backend can be connected while the Windows battery percentage is shown as unavailable.

## Pluggy alerts and preferences

Defaults are 20% low battery and 100% fully charged. Set the low threshold from 1–99 and the full threshold from 50–100; the full threshold must be greater than the low threshold. Low alerts fire when a reading crosses down to or below the low threshold. Full alerts require both a reading at/above the full threshold and a charging state.

An alert episode is not repeated while its condition remains active, including after dismiss. It can fire again after the condition clears and crosses again. **Snooze** and **Remind me** set a persistent 120-second reminder; **Dismiss** ends the current alert. When the reminder is due, the backend checks the latest reading it has for that device and resolves the reminder if the condition has cleared. Settings and actions are synchronized between connected clients.

Preferences:

- **Notifications** controls browser/Android system notifications. Browser permission is requested only after an explicit user click; Android 13+ has its own permission prompt.
- **Sound & voice** controls Pluggy's spoken output and notification sound.
- **Interaction** supports Quiet, Balanced, and Playful wording/behavior.

The database defaults to `%USERPROFILE%\.voltbuddy\state.sqlite3`. Set `VOLTBUDDY_DB_PATH` before starting the backend to use another file. Back it up to preserve settings and reminders.

## Voice and Gnani AI

Pluggy's dashboard TTS uses the browser's built-in `speechSynthesis` API when available. Android uses the platform `TextToSpeech` engine. Voice commands use browser `SpeechRecognition` where supported or Android's installed system recognition activity. Browser and OS speech providers differ; some recognition providers may process audio outside the device. Manual Snooze, Dismiss, and Remind me controls always remain available.

No Gnani integration guide, SDK configuration, or credentials were present in the inspected repository/environment. Therefore, this implementation does **not** call Gnani and does not claim a Gnani integration. Battery monitoring, alerts, preferences, and reminders continue to work without speech APIs or credentials.

## Screenshot

The dashboard screenshot is captured from the running local app: it shows a live Windows reading and the realistic disconnected Android state:

![VoltBuddy dashboard with Pluggy and disconnected device states](docs/screenshots/voltbuddy-dashboard.png)

## Hackathon presentation

**Problem:** Phone and laptop battery warnings are isolated, easy to miss, and rarely offer a shared view across devices.

**Solution:** VoltBuddy turns local battery readings into one synchronized, glanceable view and a friendly companion that makes cross-device alerts actionable.

**Technical architecture:** Android battery broadcasts and Windows `psutil` sampling feed a local FastAPI service. WebSockets distribute live states and Pluggy actions; SQLite persists preferences and reminder/alert state. React/Vite and native Kotlin render the same Pluggy identity.

**AI role:** No generative AI is used. Speech output and optional speech recognition come from browser/OS platform APIs, and are explicitly optional. This keeps the core experience deterministic, private to the local network, and usable when speech is unavailable.

**What makes Pluggy different:** It unifies two devices, deduplicates threshold episodes, synchronizes dismiss/snooze actions, and checks whether a condition still applies before a reminder instead of repeating generic alerts blindly.

### Reliable demo sequence

1. Start the backend and dashboard on the Windows laptop; point out that the token stays local and is not embedded in the frontend.
2. Pair the Android app using the live laptop IP and backend token. Show the phone and laptop battery cards update.
3. Save a low threshold just above the phone's current percentage, or use a controlled test reading in a development environment, and show Pluggy's concerned alert on both devices.
4. Press **Snooze · 2 min** and show the sleeping expression and scheduled reminder state. For a short live presentation, explain that the timer is intentionally two minutes; do not claim a shortened timer as the product behavior.
5. If practical, raise the battery above the threshold and wait for the reminder time to demonstrate that the condition is rechecked and the alert is resolved. Otherwise show persisted settings/reminder state and describe this as an unperformed timing test.
6. Demonstrate Dismiss, browser/Android notification permission, and speech controls only if the target device/browser supports them.
7. Disconnect/reconnect Wi-Fi or the app once to show the connection indicator and retry behavior.

## Verification

From the project root:

```powershell
python -m pip install -r backend\requirements-dev.txt
python -m pytest backend\tests -q
cd frontend
npm run build
```

Automated backend tests exercise status/auth, strict battery payload validation, WebSocket updates and disconnect state, settings persistence/synchronization, low/full threshold alerts and deduplication, and persistent reminder behavior. They use mocked Windows battery readings and an in-process test client; passing tests do not establish physical-device Wi-Fi behavior.

Latest local verification: **35 backend tests passed** and **`npm run build` succeeded**. Pytest reports one upstream Starlette deprecation warning about its `httpx` test-client integration. Android compilation was not run because this checkout does not include a Gradle wrapper and no Gradle/Android SDK executable was available in the environment.

### Not verified in this environment

- A physical Android build/install and real phone-to-laptop pairing over Wi-Fi
- Actual Windows battery telemetry on a supported laptop and behavior across that laptop's sleep/network transitions
- Android 13+ notification permission, notification sound, and platform TTS on a device
- Browser/OS speech recognition provider behavior and privacy characteristics
- Waiting a full two minutes in a physical end-to-end demo (unit tests adjust the stored deadline to cover due/reminder logic)
- Router/firewall settings on the target event network

Android build/install, physical phone pairing, and Windows network/firewall behavior remain manual-test items. The backend and frontend results above were run against the current checkout.

## Security and limitations

The pairing token authenticates HTTP/WebSocket access, and incoming battery messages are strictly validated. The token is persisted locally and is not included in frontend source or build configuration. However, the current LAN transport is plain HTTP/WebSocket (`ws://`), not TLS: a trusted Wi-Fi network is required, and a nearby network observer could potentially capture the token/traffic. Do not expose port 8000 to the public internet or use VoltBuddy on an untrusted network. Windows Firewall should allow only the private-network profile.

Android battery updates depend on the app's active process and OS battery broadcasts; this prototype does not implement a foreground service or guarantee background delivery after Android suspends/kills the app. A reminder re-checks the last known battery condition of a connected device. Connection freshness comes from heartbeats (every 30 seconds from Android). A device with no heartbeat or battery message for 90 seconds stops driving alerts and reminders: existing alerts are kept unchanged, and the stored reading is re-checked when a heartbeat resumes. A device with no heartbeat or battery message for 15 minutes is treated as expired; an explicitly disconnected device is treated as unavailable immediately. Both cases stop stale readings from triggering alerts. After a backend restart, devices stay disconnected until they reconnect. Browser notification/speech support varies by browser. These constraints do not block local manual controls or the core backend reminder state.
