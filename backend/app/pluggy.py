import os
import sqlite3
import uuid
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Iterator


DEFAULT_SETTINGS = {
    "low_threshold": 20,
    "full_threshold": 100,
    "notifications_enabled": True,
    "sound_enabled": True,
    "intensity": "balanced",
}
SNOOZE_SECONDS = 120
# Connection freshness is driven by heartbeats (every 30 s) and battery messages.
# This limit is a safeguard for sockets that die without a close frame.
MAX_CONNECTION_SILENCE_SECONDS = 15 * 60
# Alerts and reminders are evaluated only while a device has been heard from this recently.
# Matches the dashboard's HEARTBEAT_STALE_MS (90 s, i.e. three missed 30 s heartbeats).
ALERT_FRESHNESS_SECONDS = 90
INTENSITIES = {"quiet", "balanced", "playful"}


def _now() -> datetime:
    return datetime.now(timezone.utc)


def _iso(value: datetime) -> str:
    return value.isoformat()


class PluggyService:
    def __init__(self, database_path: str | Path | None = None) -> None:
        configured_path = database_path or os.environ.get("VOLTBUDDY_DB_PATH")
        self.database_path = Path(configured_path) if configured_path else (
            Path.home() / ".voltbuddy" / "state.sqlite3"
        )
        self._initialize()

    def _connect(self) -> sqlite3.Connection:
        connection = sqlite3.connect(self.database_path, timeout=5)
        connection.row_factory = sqlite3.Row
        return connection

    @contextmanager
    def _connection(self) -> Iterator[sqlite3.Connection]:
        connection = self._connect()
        try:
            with connection:
                yield connection
        finally:
            connection.close()

    def _initialize(self) -> None:
        self.database_path.parent.mkdir(parents=True, exist_ok=True)
        with self._connection() as connection:
            connection.executescript(
                """
                CREATE TABLE IF NOT EXISTS settings (
                    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
                    low_threshold INTEGER NOT NULL,
                    full_threshold INTEGER NOT NULL,
                    notifications_enabled INTEGER NOT NULL DEFAULT 1,
                    sound_enabled INTEGER NOT NULL DEFAULT 1,
                    intensity TEXT NOT NULL DEFAULT 'balanced'
                );
                CREATE TABLE IF NOT EXISTS readings (
                    device TEXT PRIMARY KEY,
                    percentage INTEGER NOT NULL,
                    charging INTEGER NOT NULL,
                    updated_at TEXT NOT NULL,
                    reading_at TEXT NOT NULL,
                    seen_at TEXT,
                    connected INTEGER NOT NULL DEFAULT 1
                );
                CREATE TABLE IF NOT EXISTS alerts (
                    id TEXT PRIMARY KEY,
                    device TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    status TEXT NOT NULL,
                    percentage INTEGER NOT NULL,
                    remind_at TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                );
                """
            )
            reading_columns = {
                row["name"] for row in connection.execute("PRAGMA table_info(readings)")
            }
            if "reading_at" not in reading_columns:
                connection.execute("ALTER TABLE readings ADD COLUMN reading_at TEXT")
                connection.execute("UPDATE readings SET reading_at = updated_at WHERE reading_at IS NULL")
            if "connected" not in reading_columns:
                connection.execute("ALTER TABLE readings ADD COLUMN connected INTEGER NOT NULL DEFAULT 1")
            if "seen_at" not in reading_columns:
                connection.execute("ALTER TABLE readings ADD COLUMN seen_at TEXT")
            connection.execute("UPDATE readings SET seen_at = reading_at WHERE seen_at IS NULL")
            setting_columns = {
                row["name"] for row in connection.execute("PRAGMA table_info(settings)")
            }
            for column, definition in (
                ("notifications_enabled", "INTEGER NOT NULL DEFAULT 1"),
                ("sound_enabled", "INTEGER NOT NULL DEFAULT 1"),
                ("intensity", "TEXT NOT NULL DEFAULT 'balanced'"),
            ):
                if column not in setting_columns:
                    connection.execute(f"ALTER TABLE settings ADD COLUMN {column} {definition}")
            connection.execute(
                """
                INSERT OR IGNORE INTO settings
                    (singleton, low_threshold, full_threshold)
                VALUES (1, ?, ?)
                """,
                (DEFAULT_SETTINGS["low_threshold"], DEFAULT_SETTINGS["full_threshold"]),
            )
            # A process restart cannot prove that a device is still connected.
            # Devices must send a fresh reading before becoming live again.
            connection.execute("UPDATE readings SET connected = 0")

    def get_settings(self) -> dict[str, Any]:
        with self._connection() as connection:
            row = connection.execute(
                """
                SELECT low_threshold, full_threshold, notifications_enabled,
                       sound_enabled, intensity
                FROM settings WHERE singleton = 1
                """
            ).fetchone()
        settings = dict(row)
        settings["notifications_enabled"] = bool(settings["notifications_enabled"])
        settings["sound_enabled"] = bool(settings["sound_enabled"])
        return settings

    def update_settings(
        self,
        low_threshold: int,
        full_threshold: int,
        notifications_enabled: bool = True,
        sound_enabled: bool = True,
        intensity: str = "balanced",
    ) -> dict[str, Any]:
        if not 1 <= low_threshold <= 99:
            raise ValueError("Low-battery threshold must be between 1 and 99.")
        if not 50 <= full_threshold <= 100:
            raise ValueError("Fully-charged threshold must be between 50 and 100.")
        if full_threshold <= low_threshold:
            raise ValueError("Fully-charged threshold must be greater than low-battery threshold.")
        if intensity not in INTENSITIES:
            raise ValueError("Interaction intensity must be quiet, balanced, or playful.")
        with self._connection() as connection:
            connection.execute(
                """
                UPDATE settings SET low_threshold = ?, full_threshold = ?,
                    notifications_enabled = ?, sound_enabled = ?, intensity = ?
                WHERE singleton = 1
                """,
                (
                    low_threshold,
                    full_threshold,
                    int(notifications_enabled),
                    int(sound_enabled),
                    intensity,
                ),
            )
            self._evaluate_stored_readings(connection, _now())
        return self.get_settings()

    def _evaluate_stored_readings(self, connection: sqlite3.Connection, now: datetime) -> None:
        for reading in connection.execute(
            "SELECT device, percentage, charging, seen_at FROM readings WHERE connected = 1"
        ).fetchall():
            if self._connection_expired(reading, now):
                connection.execute("UPDATE readings SET connected = 0 WHERE device = ?", (reading["device"],))
                continue
            if not self._alert_fresh(reading, now):
                # Silent but not yet expired: the old reading must not drive alerts.
                continue
            self._evaluate_alerts(
                connection,
                reading["device"],
                reading["percentage"],
                bool(reading["charging"]),
                now,
                force_crossing=True,
            )

    @staticmethod
    def _connection_expired(row: sqlite3.Row, now: datetime) -> bool:
        """A device is expired when no heartbeat or battery message arrived recently.

        The battery condition itself is not aged: an idle, healthy device keeps its
        last known reading for as long as its connection is fresh.
        """
        seen_at = row["seen_at"]
        if not seen_at:
            return True
        return (now - datetime.fromisoformat(seen_at)).total_seconds() > MAX_CONNECTION_SILENCE_SECONDS

    @staticmethod
    def _alert_fresh(row: sqlite3.Row, now: datetime) -> bool:
        """True while the device was heard from within the alert freshness window."""
        seen_at = row["seen_at"]
        if not seen_at:
            return False
        return (now - datetime.fromisoformat(seen_at)).total_seconds() <= ALERT_FRESHNESS_SECONDS

    def snapshot(self) -> dict[str, Any]:
        now = _now()
        with self._connection() as connection:
            settings = connection.execute(
                """
                SELECT low_threshold, full_threshold, notifications_enabled,
                       sound_enabled, intensity
                FROM settings WHERE singleton = 1
                """
            ).fetchone()
            alerts = connection.execute(
                """
                SELECT id, device, kind, status, percentage, remind_at, created_at, updated_at
                FROM alerts WHERE status IN ('active', 'snoozed', 'reminding')
                ORDER BY created_at DESC
                """
            ).fetchall()
            history = connection.execute(
                """
                SELECT id, device, kind, status, percentage, remind_at, created_at, updated_at
                FROM alerts
                ORDER BY updated_at DESC
                LIMIT 10
                """
            ).fetchall()
            fresh_devices = {
                row["device"]
                for row in connection.execute(
                    "SELECT device, seen_at, connected FROM readings"
                ).fetchall()
                if row["connected"] and self._alert_fresh(row, now)
            }
        settings_dict = dict(settings)
        settings_dict["notifications_enabled"] = bool(settings_dict["notifications_enabled"])
        settings_dict["sound_enabled"] = bool(settings_dict["sound_enabled"])
        return {
            "name": "Pluggy",
            "personality": "A friendly, supportive pocket pal.",
            "settings": settings_dict,
            "alerts": [
                {
                    **dict(alert),
                    "expression": "concerned" if alert["kind"] == "low" else "happy",
                    "message": self._message(alert["device"], alert["kind"], alert["percentage"]),
                    "remind_at": alert["remind_at"],
                    "created_at": alert["created_at"],
                    "reminder_due": bool(
                        alert["status"] == "active"
                        or (
                            alert["remind_at"]
                            and alert["device"] in fresh_devices
                            and datetime.fromisoformat(alert["remind_at"]) <= now
                        )
                    ),
                }
                for alert in alerts
            ],
            "history": [
                {
                    **dict(item),
                    "message": self._message(item["device"], item["kind"], item["percentage"]),
                }
                for item in history
            ],
        }

    @staticmethod
    def _message(device: str, kind: str, percentage: int) -> str:
        device_name = "your phone" if device == "android" else "your laptop"
        if kind == "low":
            return f"{device_name.capitalize()} is at {percentage}%. Let's find a charger soon."
        return f"{device_name.capitalize()} is fully charged. Ready when you are!"

    def record_battery(self, device: str, percentage: int, charging: bool) -> None:
        if device not in {"android", "windows"}:
            raise ValueError("Unknown battery device.")
        now = _now()
        with self._connection() as connection:
            connection.execute("BEGIN IMMEDIATE")
            self._evaluate_alerts(connection, device, percentage, charging, now)
            connection.execute(
                """
                INSERT INTO readings (device, percentage, charging, updated_at, reading_at, seen_at, connected)
                VALUES (?, ?, ?, ?, ?, ?, 1)
                ON CONFLICT(device) DO UPDATE SET
                    percentage = excluded.percentage,
                    charging = excluded.charging,
                    updated_at = excluded.updated_at,
                    reading_at = excluded.reading_at,
                    seen_at = excluded.seen_at,
                    connected = 1
                """,
                (device, percentage, int(charging), _iso(now), _iso(now), _iso(now)),
            )
            connection.commit()

    def _evaluate_alerts(
        self,
        connection: sqlite3.Connection,
        device: str,
        percentage: int,
        charging: bool,
        now: datetime,
        force_crossing: bool = False,
    ) -> bool:
        """Create, refresh or resolve alerts for a reading. Returns True if any alert row changed."""
        changed = False
        settings = connection.execute(
            "SELECT low_threshold, full_threshold FROM settings WHERE singleton = 1"
        ).fetchone()
        previous = connection.execute(
            "SELECT percentage, charging FROM readings WHERE device = ?", (device,)
        ).fetchone()
        was_low = bool(
            previous
            and not previous["charging"]
            and previous["percentage"] <= settings["low_threshold"]
        )
        was_full = bool(
            previous
            and previous["charging"]
            and previous["percentage"] >= settings["full_threshold"]
        )
        low_applies = not charging and percentage <= settings["low_threshold"]
        full_applies = charging and percentage >= settings["full_threshold"]
        for kind, applies, crossed in (
            ("low", low_applies, low_applies and not was_low),
            ("full", full_applies, full_applies and not was_full),
        ):
            existing = connection.execute(
                """SELECT id, status, percentage FROM alerts
                   WHERE device = ? AND kind = ? AND status IN ('active', 'snoozed', 'reminding', 'dismissed')
                   ORDER BY created_at DESC LIMIT 1""",
                (device, kind),
            ).fetchone()
            if applies and (existing is None or existing["status"] == "dismissed") and (
                crossed or (force_crossing and existing is None)
            ):
                connection.execute(
                    """INSERT INTO alerts
                       (id, device, kind, status, percentage, remind_at, created_at, updated_at)
                       VALUES (?, ?, ?, 'active', ?, NULL, ?, ?)""",
                    (str(uuid.uuid4()), device, kind, percentage, _iso(now), _iso(now)),
                )
                changed = True
            elif applies and existing is not None and existing["status"] in {"active", "snoozed", "reminding"}:
                if existing["percentage"] != percentage:
                    # Keep updated_at unchanged so percentage fluctuations while already
                    # below/above threshold do not re-trigger notifications or voice alerts.
                    connection.execute(
                        "UPDATE alerts SET percentage = ? WHERE id = ?",
                        (percentage, existing["id"]),
                    )
                    changed = True
            elif not applies and existing is not None and existing["status"] in {"active", "snoozed", "reminding", "dismissed"}:
                connection.execute(
                    "UPDATE alerts SET status = 'resolved', remind_at = NULL, updated_at = ? WHERE id = ?",
                    (_iso(now), existing["id"]),
                )
                changed = True
        return changed

    def mark_disconnected(self, device: str) -> None:
        if device not in {"android", "windows"}:
            raise ValueError("Unknown battery device.")
        with self._connection() as connection:
            connection.execute("UPDATE readings SET connected = 0 WHERE device = ?", (device,))

    def touch_connection(self, device: str) -> bool:
        """Record a heartbeat from a live, authenticated connection.

        This refreshes connection freshness and never changes the battery reading or
        reading_at. When the device resumes after a stale or disconnected period, its
        stored reading is evaluated again; that is the only way a heartbeat can touch
        alerts. Returns True only if that re-evaluation changed an alert row.
        """
        if device not in {"android", "windows"}:
            raise ValueError("Unknown battery device.")
        now = _now()
        with self._connection() as connection:
            row = connection.execute(
                "SELECT percentage, charging, connected, seen_at FROM readings WHERE device = ?",
                (device,),
            ).fetchone()
            resumed = row is not None and not (bool(row["connected"]) and self._alert_fresh(row, now))
            connection.execute(
                "UPDATE readings SET seen_at = ?, connected = 1 WHERE device = ?",
                (_iso(now), device),
            )
            if not resumed:
                return False
            return self._evaluate_alerts(
                connection,
                device,
                row["percentage"],
                bool(row["charging"]),
                now,
                force_crossing=True,
            )

    def act(self, alert_id: str, action: str) -> dict[str, Any]:
        if action not in {"snooze", "dismiss", "remind"}:
            raise ValueError("Action must be 'snooze', 'dismiss', or 'remind'.")
        now = _now()
        with self._connection() as connection:
            row = connection.execute(
                "SELECT id, status FROM alerts WHERE id = ?", (alert_id,)
            ).fetchone()
            if row is None or row["status"] not in {"active", "snoozed", "reminding"}:
                raise ValueError("That alert is no longer active.")
            if action in {"snooze", "remind"}:
                remind_at = _iso(now + timedelta(seconds=SNOOZE_SECONDS))
                connection.execute(
                    "UPDATE alerts SET status = ?, remind_at = ?, updated_at = ? WHERE id = ?",
                    ("snoozed" if action == "snooze" else "reminding", remind_at, _iso(now), alert_id),
                )
            else:
                connection.execute(
                    "UPDATE alerts SET status = 'dismissed', remind_at = NULL, updated_at = ? WHERE id = ?",
                    (_iso(now), alert_id),
                )
        return self.snapshot()

    def remind_due(self) -> bool:
        now = _now()
        changed = False
        with self._connection() as connection:
            due_rows = connection.execute(
                """
                SELECT id, device, kind, remind_at FROM alerts
                WHERE status IN ('snoozed', 'reminding') AND remind_at <= ?
                """,
                (_iso(now),),
            ).fetchall()
            for alert in due_rows:
                reading = connection.execute(
                    "SELECT percentage, charging, connected, seen_at FROM readings WHERE device = ?",
                    (alert["device"],),
                ).fetchone()
                settings = connection.execute(
                    "SELECT low_threshold, full_threshold FROM settings WHERE singleton = 1"
                ).fetchone()
                if reading and reading["connected"] and self._connection_expired(reading, now):
                    connection.execute(
                        "UPDATE readings SET connected = 0 WHERE device = ?", (alert["device"],)
                    )
                    reading = None
                elif reading and reading["connected"] and not self._alert_fresh(reading, now):
                    # Silent but not yet expired: leave the reminder untouched until a heartbeat resumes.
                    continue
                still_applies = bool(
                    reading
                    and reading["connected"]
                    and (
                        (
                            alert["kind"] == "low"
                            and not reading["charging"]
                            and reading["percentage"] <= settings["low_threshold"]
                        )
                        or (
                            alert["kind"] == "full"
                            and reading["charging"]
                            and reading["percentage"] >= settings["full_threshold"]
                        )
                    )
                )
                if still_applies:
                    connection.execute(
                        "UPDATE alerts SET status = 'active', remind_at = NULL, updated_at = ? WHERE id = ?",
                        (_iso(now), alert["id"]),
                    )
                else:
                    connection.execute(
                        "UPDATE alerts SET status = 'resolved', remind_at = NULL, updated_at = ? WHERE id = ?",
                        (_iso(now), alert["id"]),
                    )
                changed = True
        return changed

