# VoltBuddy 🔋

**Your phone and laptop batteries, together in one place.**

VoltBuddy is a local-network battery monitoring application that connects an Android phone and a Windows laptop through a FastAPI backend. It brings both battery readings into one dashboard and uses **Pluggy**, a friendly battery companion, to deliver synchronized alerts and reminders.

Pluggy is designed to make battery monitoring feel a little more personal: a gentle nudge when a device needs charging and a celebration when it reaches its configured full-charge threshold.

---

## ✨ Features

### Cross-device battery monitoring
- Monitor Android phone battery percentage and charging status.
- Monitor Windows laptop battery percentage and charging status.
- View both devices together in a React dashboard.
- Synchronize live device states between the dashboard and Android app.
- Display connection status and distinguish current readings from stale readings.

### Pluggy — your battery companion
- Animated dashboard character and native Android companion.
- Multiple expressions reflecting battery and alert states.
- Friendly low-battery and full-charge messages.
- Quiet, Balanced and Playful interaction modes.
- Optional spoken alerts using browser speech synthesis and Android Text-to-Speech.

### Smart alerts and reminders
- Configurable low-battery and fully-charged thresholds.
- Low-battery alerts when a device crosses its configured threshold.
- Full-charge alerts when a device is charging at or above its configured threshold.
- Alert deduplication to avoid repeatedly generating the same alert.
- Snooze, Dismiss and Remind me actions.
- Persistent two-minute reminders that recheck the latest available battery condition before firing.

### Voice interaction
- Hear Pluggy's spoken messages.
- Use voice input to say **Snooze**, **Dismiss** or **Remind me**.
- Browser speech recognition and Android's installed system speech-recognition provider are used where available.
- Manual controls remain available when speech recognition is unavailable.

### Android background connectivity
- Foreground service maintains the phone-to-backend WebSocket connection.
- Automatic reconnection after network interruptions when enabled.
- Battery updates and periodic heartbeats.
- Android notifications with separate audible and silent notification channels.
- User-controlled connection and notification settings.

### Local-first design
- Local SQLite database for settings, readings and alert state.
- No cloud account required.
- No paid API required for core functionality.
- Battery monitoring and alert logic work independently of speech services.

---

## 🛠️ Technology stack

| Component | Technologies |
|---|---|
| Backend | Python, FastAPI, Uvicorn |
| Database | SQLite |
| Windows monitoring | psutil |
| Real-time communication | WebSockets |
| Dashboard | React, Vite, CSS |
| Android application | Kotlin, Android SDK |
| Android networking | OkHttp |
| Android speech | Text-to-Speech and system speech recognition |
| Browser speech | Web Speech APIs |

---

## 🏗️ Architecture

```mermaid
flowchart TD
    A[Android Phone] -->|Battery readings and heartbeat| B[FastAPI Backend]
    C[Windows Laptop] -->|Battery monitoring via psutil| B
    B <-->|Persistent state| D[(SQLite Database)]
    B -->|WebSocket updates| E[React Dashboard]
    B -->|WebSocket updates| A
    E -->|Settings and alert actions| B
    A -->|Settings and alert actions| B
    E --> F[Pluggy]
    A --> F
```

### How it works

1. The Android application reads battery information from Android battery APIs.
2. The backend monitors Windows battery information using `psutil`.
3. Both devices communicate with the backend over authenticated WebSocket connections.
4. The backend evaluates battery readings against saved thresholds.
5. Alert states, settings and reminders are persisted in SQLite.
6. The dashboard and Android application receive synchronized updates.
7. Users can interact with Pluggy through the available manual and voice controls.

---

## 📁 Project structure

```text
pluggy/
│
├── backend/
│   ├── app/
│   │   ├── main.py
│   │   ├── models.py
│   │   ├── monitor.py
│   │   ├── pluggy.py
│   │   ├── security.py
│   │   └── state.py
│   ├── tests/
│   ├── requirements.txt
│   └── requirements-dev.txt
│
├── frontend/
│   ├── src/
│   │   ├── App.jsx
│   │   ├── Pluggy.jsx
│   │   └── ...
│   ├── package.json
│   └── ...
│
├── android/
│   ├── app/
│   │   └── src/main/
│   │       ├── java/com/voltbuddy/
│   │       └── AndroidManifest.xml
│   ├── build.gradle.kts
│   └── gradlew
│
├── docs/
│   └── screenshots/
│
└── README.md
```

---

## ⚙️ Requirements

- Windows 10 or Windows 11.
- Python 3.10 or later.
- Node.js 20 or later.
- Android Studio and a compatible Android SDK.
- JDK 17.
- An Android phone.
- A trusted Wi-Fi network shared by the Windows laptop and Android phone.

The Android phone and Windows laptop must be able to communicate over the local network.

---

## 🚀 Getting started

### 1. Clone the repository

```bash
git clone https://github.com/Smrithi-krishna/pluggy.git
cd pluggy
```

### 2. Set up the backend

Open PowerShell in the project directory:

```powershell
py -3.12 -m venv .venv
.\.venv\Scripts\Activate.ps1
python -m pip install -r backend\requirements.txt
```

Start the backend:

```powershell
python -m uvicorn backend.app.main:app --host 0.0.0.0 --port 8000
```

The backend will be available at:

```text
http://localhost:8000
```

Check backend health:

```text
http://localhost:8000/health
```

### 3. Pairing token

Open the following URL in a browser on the Windows laptop:

```text
http://localhost:8000/api/pairing-token
```

Retrieve the generated pairing token.

The token is used to authenticate the dashboard and Android application. Keep it private and never commit it to the repository.

The token is stored locally beside the SQLite database and remains stable across backend restarts.

### 4. Start the dashboard

Open another PowerShell window:

```powershell
cd frontend
npm install
npm run dev -- --host 0.0.0.0
```

Open the Vite development URL, normally:

```text
http://localhost:5173
```

The dashboard retrieves the pairing token through the backend's local-only endpoint.

### 5. Install and connect the Android application

1. Open the `android` directory in Android Studio.
2. Allow Gradle to synchronize the project.
3. Connect an Android phone or start an emulator.
4. Build and install the Android application.
5. Start the backend and ensure the phone and laptop share the same Wi-Fi network.
6. Find the laptop's current Wi-Fi IPv4 address using `ipconfig`.
7. Enter the laptop IP address and pairing token in VoltBuddy.
8. Tap **Connect**.

Use the laptop's current network IP address instead of `localhost` when pairing a physical Android phone.

### Build the Android APK

From the `android` directory:

```powershell
.\gradlew.bat assembleDebug
```

The debug APK is generated at:

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

---

## 🔔 Pluggy settings and behaviour

| Setting | Description |
|---|---|
| Low battery | Threshold for low-battery alerts; default 20%. |
| Fully charged | Threshold for full-charge alerts; default 100%. |
| Notifications | Enables or disables system notifications. |
| Sound & voice | Controls spoken alerts and notification sound behaviour. |
| Interaction | Quiet, Balanced or Playful interaction style. |

### Alert actions

- **Snooze:** Temporarily pauses an alert and schedules a two-minute reminder.
- **Dismiss:** Dismisses the current alert.
- **Remind me:** Schedules another reminder after two minutes.

The backend checks the latest available device reading before sending a reminder. If the battery condition no longer applies, the reminder is resolved instead of unnecessarily repeating the alert.

---

## 🔐 Security and privacy

VoltBuddy uses a pairing token to authenticate HTTP requests and WebSocket connections.

- The pairing token is generated and stored locally.
- The dashboard does not embed the token in its frontend build.
- Incoming battery messages are validated.
- The pairing-token endpoint is restricted to local requests.
- Battery readings, settings and reminder state are stored in a local SQLite database.

**Network limitation:** The current local-network HTTP and WebSocket transport uses `http://` and `ws://`, not TLS. Use VoltBuddy only on a trusted private network. Do not expose backend port `8000` to the public internet or use the application on untrusted Wi-Fi.

Speech recognition and speech synthesis depend on the browser or Android system provider. Depending on the provider, voice processing may occur outside the device.

---

## 🧪 Testing

### Backend tests

From the project root:

```powershell
.\.venv\Scripts\Activate.ps1
python -m pip install -r backend\requirements-dev.txt
python -m pytest backend\tests -q
```

### Frontend production build

```powershell
cd frontend
npm run build
```

### Android build

```powershell
cd android
.\gradlew.bat compileDebugKotlin assembleDebug
```

Automated tests cover backend authentication, battery payload validation, state updates, alert evaluation, settings persistence, WebSocket behaviour and reminder handling.

Physical Android installation, notification behaviour and real phone-to-laptop network connectivity should also be tested on the target devices.

---

## 🗺️ Roadmap

- [x] Android battery monitoring.
- [x] Windows laptop battery monitoring.
- [x] Real-time synchronization.
- [x] Pluggy companion and expressions.
- [x] Configurable battery thresholds.
- [x] Persistent alerts and reminders.
- [x] Android foreground connectivity service.
- [x] Notification and sound preferences.
- [x] Browser and Android voice interaction.
- [ ] Explore Gnani AI integration for richer voice-command interaction.
- [ ] Further improve cross-device reliability and user experience.

*The Gnani AI integration is an experimental future direction, not part of the current implementation.*

---

## 🎬 Demo

A demonstration video and additional screenshots will be added here.

---

## 💡 Project motivation

Battery warnings are usually isolated to individual devices. When working across a phone and laptop, it can be easy to miss a notification or lose track of which device needs charging.

VoltBuddy brings both devices into one synchronized experience, with Pluggy acting as a friendly companion that turns battery monitoring into something more approachable.

The project combines native Android development, backend engineering, real-time communication, persistent state management and frontend development into one local-first application.

---

**Built with curiosity, code and a little companion named Pluggy. 💜**

Repository: [Smrithi-krishna/pluggy](https://github.com/Smrithi-krishna/pluggy)
