import { useEffect, useRef, useState } from "react";
import Pluggy from "./Pluggy.jsx";

const apiBase = (import.meta.env.VITE_API_BASE_URL || "http://localhost:8000").replace(/\/$/, "");
const socketBase = apiBase.replace(/^http/, "ws");

const emptyStatus = {
  android: { connected: false, percentage: null, charging: null },
  windows: { connected: false, percentage: null, charging: null },
  pluggy: {
    name: "Pluggy",
    settings: {
      low_threshold: 20,
      full_threshold: 100,
      notifications_enabled: true,
      sound_enabled: true,
      intensity: "balanced",
    },
    alerts: [],
  },
};

function latestDeviceReadingAt(data) {
  const timestamps = [data?.android?.reading_at, data?.windows?.reading_at]
    .filter(Boolean)
    .map((value) => new Date(value))
    .filter((value) => !Number.isNaN(value.getTime()))
    .sort((a, b) => b - a);
  return timestamps[0] || null;
}

// Phones send a heartbeat every 30 s; allow two missed heartbeats before showing a warning.
const HEARTBEAT_STALE_MS = 90_000;

function heartbeatFresh(battery, now) {
  if (!battery?.connected || !battery?.seen_at) return false;
  const seenAt = new Date(battery.seen_at);
  return !Number.isNaN(seenAt.getTime()) && now - seenAt.getTime() <= HEARTBEAT_STALE_MS;
}

function BatteryCard({ device, label, battery, now }) {
  const percent = battery?.percentage;
  const known = typeof percent === "number";
  const readingAt = battery?.reading_at ? new Date(battery.reading_at) : null;
  const connected = Boolean(battery?.connected);
  const heartbeatStale = connected && !heartbeatFresh(battery, now);
  // Only a live, recently seen connection counts as current; otherwise the card shows the last reading.
  const stale = known && (!connected || heartbeatStale);
  const charging = battery?.charging;
  const chargeLabel = charging === null || charging === undefined
    ? "Charging status unavailable"
    : device === "laptop"
      ? charging ? "Plugged in" : "On battery"
      : charging ? "Charging" : "On battery";
  return (
    <article className={`device-card ${device}`}>
      <div className="card-top">
        <div className={`device-icon ${device}`} aria-hidden="true" />
        <div className="connection">
          <span className={`status-dot ${connected && !heartbeatStale ? "online" : ""}`} />
          {connected ? (heartbeatStale ? "No heartbeat" : "Connected") : "Disconnected"}
        </div>
      </div>
      <h2>{label}</h2>
      <div className="battery-reading">
        <strong>{known ? `${percent}%` : "--"}</strong>
        <span>{stale ? "last reading" : known ? "battery" : "No reading yet"}</span>
      </div>
      <div className="battery-track" aria-label={known ? `${percent}% battery` : "Battery level unavailable"}>
        <div className="battery-fill" style={{ width: `${known ? percent : 0}%` }} />
      </div>
      <p className="charge-status">
        <span aria-hidden="true">{charging === true ? "⚡" : charging === false ? "◉" : "·"}</span>
        {chargeLabel}
      </p>
      {readingAt && known && (
        <p className="card-hint">Last reading {readingAt.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" })}</p>
      )}
      {!connected && (
        <p className="card-hint">
          {stale
            ? "Disconnected — showing the last reading received."
            : device === "phone" ? "Open VoltBuddy on Android and connect to this laptop." : "Waiting for the Windows battery monitor."}
        </p>
      )}
      {heartbeatStale && (
        <p className="card-hint">No recent heartbeat — showing the last reading received.</p>
      )}
      {connected && !known && device === "laptop" && (
        <p className="card-hint">Windows is connected, but this computer has no battery sensor.</p>
      )}
    </article>
  );
}

export default function App() {
  const [status, setStatus] = useState(emptyStatus);
  const [now, setNow] = useState(() => Date.now());
  const [backendOnline, setBackendOnline] = useState(false);
  const [lastUpdated, setLastUpdated] = useState(null);
  const [pluggyExpression, setPluggyExpression] = useState("idle");
  const [heardCommand, setHeardCommand] = useState("");
  const [speechSupported, setSpeechSupported] = useState(false);
  const [pairingToken, setPairingToken] = useState("");
  const [settingsDraft, setSettingsDraft] = useState(emptyStatus.pluggy.settings);
  const [settingsMessage, setSettingsMessage] = useState("");
  const [savingSettings, setSavingSettings] = useState(false);
  const lastAnnouncedAlert = useRef("");
  const lastNotifiedAlert = useRef("");
  const speaking = useRef(false);
  const speechToken = useRef(0);
  const speechTimeout = useRef(null);
  const latestExpression = useRef("idle");
  const settingsRevision = useRef(0);
  const savedSettingsRevision = useRef(0);
  const isSettingsDirty = () => settingsRevision.current !== savedSettingsRevision.current;

  useEffect(() => {
    const timer = window.setInterval(() => setNow(Date.now()), 15_000);
    return () => window.clearInterval(timer);
  }, []);

  const pluggy = status.pluggy || emptyStatus.pluggy;
  const alerts = pluggy.alerts || [];
  const settings = pluggy.settings || settingsDraft;
  const activeAlert = alerts.find((alert) => alert.status === "active")
    || alerts.find((alert) => alert.status === "reminding")
    || alerts.find((alert) => alert.status === "snoozed");

  const runAlertAction = async (action, alert = activeAlert) => {
    if (!alert) return;
    try {
      const response = await fetch(`${apiBase}/api/pluggy/action`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Authorization: `Bearer ${pairingToken}`,
        },
        body: JSON.stringify({ alert_id: alert.id, action }),
      });
      if (!response.ok) throw new Error("Could not update Pluggy's reminder.");
      const result = await response.json();
      setStatus((current) => ({ ...current, pluggy: result }));
    } catch (error) {
      setSettingsMessage(error.message);
    }
  };

  useEffect(() => {
    let active = true;
    let socket;
    let retryTimer;

    const connect = async () => {
      if (!active) return;
      try {
        let token = pairingToken;
        if (!token) {
          const tokenResponse = await fetch(`${apiBase}/api/pairing-token`);
          if (!tokenResponse.ok) throw new Error("Open Pluggy's dashboard on the laptop to pair it.");
          token = (await tokenResponse.json()).token;
        }
        if (!active) return;
        setPairingToken(token);
        const response = await fetch(`${apiBase}/api/status`, {
          headers: { Authorization: `Bearer ${token}` },
        });
        if (!response.ok) throw new Error(`Backend returned ${response.status}`);
        const data = await response.json();
        if (!active) return;
        setStatus(data);
        if (!isSettingsDirty()) {
          setSettingsDraft(data.pluggy?.settings || emptyStatus.pluggy.settings);
        }
        setLastUpdated(latestDeviceReadingAt(data) || (data.updated_at ? new Date(data.updated_at) : null));
        setBackendOnline(true);
        socket = new WebSocket(`${socketBase}/ws/dashboard`, ["voltbuddy-v1", `token.${token}`]);
        socket.onopen = () => setBackendOnline(true);
        socket.onmessage = ({ data: frame }) => {
          try {
            const next = JSON.parse(frame);
            if (!active) return;
            setStatus(next);
            if (!isSettingsDirty()) {
              setSettingsDraft(next.pluggy?.settings || emptyStatus.pluggy.settings);
            }
            setLastUpdated(latestDeviceReadingAt(next) || (next.updated_at ? new Date(next.updated_at) : null));
            setBackendOnline(true);
          } catch {
            // Ignore malformed frames and retain the last known dashboard state.
          }
        };
        socket.onclose = () => {
          if (!active) return;
          setBackendOnline(false);
          retryTimer = window.setTimeout(connect, 2000);
        };
        socket.onerror = () => socket.close();
      } catch {
        if (!active) return;
        setBackendOnline(false);
        retryTimer = window.setTimeout(connect, 2000);
      }
    };

    connect();
    return () => {
      active = false;
      window.clearTimeout(retryTimer);
      socket?.close();
    };
  }, []);

  useEffect(() => {
    const supported = typeof window !== "undefined" && "speechSynthesis" in window;
    setSpeechSupported(supported);
    const nonSpeakingExpression = (() => {
      if (!activeAlert) {
        const android = status.android || {};
        const windows = status.windows || {};
        const androidLive = heartbeatFresh(android, now);
        const windowsLive = heartbeatFresh(windows, now);
        const charging = (androidLive && android.charging === true) ||
          (windowsLive && windows.charging === true);
        return !(androidLive || windowsLive) ? "disconnected" : charging ? "charging" : "idle";
      }
      return activeAlert.status === "snoozed" ? "sleeping" : (activeAlert.expression || "concerned");
    })();
    latestExpression.current = nonSpeakingExpression;
    if (!speaking.current) {
      setPluggyExpression(nonSpeakingExpression);
    }
    if (!activeAlert) {
      return;
    }
    const eventKey = `${activeAlert.id}:${activeAlert.status}:${activeAlert.updated_at}`;
    if (
      supported &&
      settings.sound_enabled &&
      settings.intensity !== "quiet" &&
      activeAlert.status !== "snoozed" &&
      lastAnnouncedAlert.current !== eventKey
    ) {
      lastAnnouncedAlert.current = eventKey;
      const phrase = settings.intensity === "playful" ? `Hey! ${activeAlert.message}` : activeAlert.message;
      speakUtterance(phrase);
    }
    if (
      settings.notifications_enabled &&
      "Notification" in window &&
      Notification.permission === "granted" &&
      lastNotifiedAlert.current !== eventKey
    ) {
      lastNotifiedAlert.current = eventKey;
      new Notification("Pluggy has a battery tip", {
        body: activeAlert.message,
        tag: eventKey,
        silent: !settings.sound_enabled || settings.intensity === "quiet",
      });
    }
  }, [
    activeAlert?.id,
    activeAlert?.status,
    activeAlert?.message,
    activeAlert?.expression,
    settings.sound_enabled,
    settings.notifications_enabled,
    settings.intensity,
    status.android?.connected,
    status.android?.charging,
    status.windows?.connected,
    status.windows?.charging,
    status.android?.seen_at,
    status.windows?.seen_at,
    now,
  ]);

  const saveThresholds = async (event) => {
    event.preventDefault();
    if (savingSettings) return;
    setSettingsMessage("");
    setSavingSettings(true);
    const requestRevision = settingsRevision.current;
    const submittedDraft = settingsDraft;
    try {
      const response = await fetch(`${apiBase}/api/pluggy/settings`, {
        method: "PUT",
        headers: {
          "Content-Type": "application/json",
          Authorization: `Bearer ${pairingToken}`,
        },
        body: JSON.stringify({
          ...submittedDraft,
          low_threshold: Number(submittedDraft.low_threshold),
          full_threshold: Number(submittedDraft.full_threshold),
        }),
      });
      const result = await response.json();
      if (!response.ok) throw new Error(result.detail?.[0]?.msg || result.detail || "Could not save thresholds.");
      setStatus((current) => ({
        ...current,
        pluggy: { ...(current.pluggy || emptyStatus.pluggy), settings: result },
      }));
      savedSettingsRevision.current = requestRevision;
      if (settingsRevision.current === requestRevision) {
        setSettingsDraft(result);
      }
      setSettingsMessage("Pluggy's shared settings saved.");
    } catch (error) {
      setSettingsMessage(String(error.message));
    } finally {
      setSavingSettings(false);
    }
  };

  const updateSettingsDraft = (patch) => {
    settingsRevision.current += 1;
    setSettingsDraft((current) => ({ ...current, ...patch }));
  };

  const speakUtterance = (message) => {
    if (typeof window === "undefined" || !("speechSynthesis" in window) || !message) return;
    const token = ++speechToken.current;
    window.clearTimeout(speechTimeout.current);
    try {
      window.speechSynthesis.cancel();
    } catch {
      // Ignore browser speech cancellation failures.
    }
    const finishSpeech = () => {
      if (speechToken.current !== token) return;
      window.clearTimeout(speechTimeout.current);
      speaking.current = false;
      setPluggyExpression(latestExpression.current);
    };
    speaking.current = true;
    setPluggyExpression("speaking");
    const utterance = new SpeechSynthesisUtterance(message);
    utterance.rate = 0.96;
    utterance.onstart = () => {
      if (speechToken.current === token) setPluggyExpression("speaking");
    };
    utterance.onend = finishSpeech;
    utterance.onerror = finishSpeech;
    // Guard against browsers that drop speech callbacks without firing onend/onerror.
    const estimatedMs = Math.max(8_000, Math.min(60_000, Math.round(message.length * 90 + 4_000)));
    speechTimeout.current = window.setTimeout(finishSpeech, estimatedMs);
    try {
      window.speechSynthesis.speak(utterance);
    } catch {
      finishSpeech();
    }
  };

  useEffect(() => {
    return () => {
      speechToken.current += 1;
      window.clearTimeout(speechTimeout.current);
      speaking.current = false;
    };
  }, []);

  const speakMessage = (message) => {
    if (!speechSupported || !settings.sound_enabled || settings.intensity === "quiet" || !message) return;
    speakUtterance(message);
  };

  const startSpeechCommand = () => {
    const Recognition = window.SpeechRecognition || window.webkitSpeechRecognition;
    if (!Recognition) {
      setHeardCommand("Voice input isn't available here. Use the buttons below.");
      return;
    }
    const recognition = new Recognition();
    recognition.lang = navigator.language || "en-US";
    recognition.onresult = (event) => {
      const command = event.results[0][0].transcript.toLowerCase();
      setHeardCommand(`Heard: “${command}”`);
      if (command.includes("snooze")) runAlertAction("snooze");
      else if (command.includes("dismiss")) runAlertAction("dismiss");
      else if (command.includes("remind")) runAlertAction("remind");
      else speakMessage("Try saying snooze, dismiss, or remind me.");
    };
    recognition.onerror = () => setHeardCommand("Didn't catch that. You can use the buttons instead.");
    try {
      recognition.start();
    } catch {
      setHeardCommand("Voice input isn't available here. Use the buttons below.");
    }
  };

  return (
    <main className="page-shell">
      <header className="topbar">
        <a className="brand" href="/" aria-label="VoltBuddy home">
          <span className="brand-mark">V</span>
          <span>volt<span className="brand-light">buddy</span></span>
        </a>
        <div className={`backend-pill ${backendOnline ? "online" : ""}`}>
          <span className="status-dot" />
          {backendOnline ? "Backend connected" : "Backend offline"}
        </div>
      </header>

      <section className="intro">
        <div className="eyebrow"><span /> YOUR DEVICES, IN SYNC</div>
        <h1>A little more <em>in control.</em></h1>
        <p>Your phone and laptop batteries, together in one place.</p>
      </section>

      {!backendOnline && (
        <div className="offline-banner" role="status">
          <span>Can't reach your Windows backend.</span>
          <span>Start the backend and check that it is available at {apiBase}.</span>
        </div>
      )}

      <section className="device-grid" aria-label="Device battery status">
          <BatteryCard device="phone" label="Android phone" battery={status.android} now={now} />
          <BatteryCard device="laptop" label="Windows laptop" battery={status.windows} now={now} />
      </section>

      <section className="pluggy-panel" aria-label="Pluggy battery companion">
        <div className="pluggy-face-wrap">
          <Pluggy expression={pluggyExpression} />
          <span className="pluggy-name">Pluggy</span>
        </div>
        <div className="pluggy-content">
          <div className="pluggy-kicker">YOUR LITTLE BATTERY PAL</div>
          <h2>{activeAlert ? activeAlert.message : "I’ll keep an eye on things."}</h2>
          <p>
            {activeAlert?.status === "snoozed"
              ? `Taking a tiny nap. I’ll check again at ${new Date(activeAlert.remind_at).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })}.`
              : activeAlert?.status === "reminding"
                ? `A little nudge is set for ${new Date(activeAlert.remind_at).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })}.`
                : activeAlert
                  ? "Here’s a gentle heads-up from Pluggy."
                  : "Friendly reminders, only when your battery needs a hand."}
          </p>
          {activeAlert && (
            <div className="pluggy-actions">
              <button onClick={() => runAlertAction("snooze")} disabled={!backendOnline}>Snooze · 2 min</button>
              <button onClick={() => runAlertAction("dismiss")} disabled={!backendOnline}>Dismiss</button>
              <button className="remind-action" onClick={() => runAlertAction("remind")} disabled={!backendOnline}>Remind me</button>
            </div>
          )}
          <div className="pluggy-voice">
            {speechSupported && <button className="voice-button" onClick={() => speakMessage(activeAlert?.message || "Hey, I'm Pluggy. Your batteries are looking good.")}>Hear Pluggy</button>}
            <button className="voice-button" onClick={startSpeechCommand}>Talk to Pluggy</button>
            {heardCommand && <span role="status">{heardCommand}</span>}
          </div>
        </div>
      </section>

      <form className="threshold-form" onSubmit={saveThresholds}>
        <div>
          <strong>Pluggy preferences</strong>
          <span>Shared across your connected devices.</span>
        </div>
        <label>Low battery
          <span><input aria-label="Low battery threshold" type="number" min="1" max="99" value={settingsDraft.low_threshold} onChange={(event) => updateSettingsDraft({ low_threshold: event.target.value })} />%</span>
        </label>
        <label>Fully charged
          <span><input aria-label="Fully charged threshold" type="number" min="50" max="100" value={settingsDraft.full_threshold} onChange={(event) => updateSettingsDraft({ full_threshold: event.target.value })} />%</span>
        </label>
        <label className="preference-toggle">
          <input type="checkbox" checked={settingsDraft.notifications_enabled} onChange={(event) => updateSettingsDraft({ notifications_enabled: event.target.checked })} />
          Notifications
        </label>
        <label className="preference-toggle">
          <input type="checkbox" checked={settingsDraft.sound_enabled} onChange={(event) => updateSettingsDraft({ sound_enabled: event.target.checked })} />
          Sound & voice
        </label>
        <label>Interaction
          <select aria-label="Pluggy interaction intensity" value={settingsDraft.intensity} onChange={(event) => updateSettingsDraft({ intensity: event.target.value })}>
            <option value="quiet">Quiet</option>
            <option value="balanced">Balanced</option>
            <option value="playful">Playful</option>
          </select>
        </label>
        {settingsDraft.notifications_enabled && "Notification" in window && Notification.permission !== "granted" && (
          <button type="button" className="notification-enable" onClick={async () => {
            try {
              const permission = await Notification.requestPermission();
              setSettingsMessage(permission === "granted" ? "Desktop notifications enabled." : "Browser notifications weren't enabled.");
            } catch {
              setSettingsMessage("Browser notifications could not be enabled here.");
            }
          }}>Enable desktop notifications</button>
        )}
        <button type="submit" disabled={!backendOnline || savingSettings}>{savingSettings ? "Saving…" : "Save"}</button>
        {settingsMessage && <span className="settings-message" role="status">{settingsMessage}</span>}
      </form>

      <footer>
        <span>Local network only <i>·</i> Your data stays with you</span>
        <span>{latestDeviceReadingAt(status)
          ? `Last reading ${latestDeviceReadingAt(status).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })}`
          : lastUpdated
            ? `Backend checked ${lastUpdated.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })}`
            : "Waiting for backend"}</span>
      </footer>
    </main>
  );
}
