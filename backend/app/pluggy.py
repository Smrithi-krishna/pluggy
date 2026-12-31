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
                    updated_at TEXT NOT NULL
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
        return self.get_settings()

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
                        or (alert["remind_at"] and datetime.fromisoformat(alert["remind_at"]) <= now)
                    ),
                }
                for alert in alerts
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
            settings = connection.execute(
                "SELECT low_threshold, full_threshold FROM settings WHERE singleton = 1"
            ).fetchone()
            previous = connection.execute(
                "SELECT percentage, charging FROM readings WHERE device = ?", (device,)
            ).fetchone()
            was_low = bool(previous and previous["percentage"] <= settings["low_threshold"])
            was_full = bool(
                previous
                and previous["charging"]
                and previous["percentage"] >= settings["full_threshold"]
            )
            is_low = percentage <= settings["low_threshold"]
            is_full = charging and percentage >= settings["full_threshold"]
            for kind, applies, crossed in (
                ("low", is_low, is_low and not was_low),
                ("full", is_full, is_full and not was_full),
            ):
                existing = connection.execute(
                    """
                    SELECT id, status FROM alerts
                    WHERE device = ? AND kind = ? AND status != 'resolved'
                    ORDER BY created_at DESC LIMIT 1
                    """,
                    (device, kind),
                ).fetchone()
                if applies and existing is None and crossed:
                    connection.execute(
                        """
                        INSERT INTO alerts
                            (id, device, kind, status, percentage, remind_at, created_at, updated_at)
                        VALUES (?, ?, ?, 'active', ?, NULL, ?, ?)
                        """,
                        (str(uuid.uuid4()), device, kind, percentage, _iso(now), _iso(now)),
                    )
                elif applies and existing is not None and existing["status"] in {"active", "snoozed", "reminding"}:
                    connection.execute(
                        "UPDATE alerts SET percentage = ?, updated_at = ? WHERE id = ?",
                        (percentage, _iso(now), existing["id"]),
                    )
                elif not applies and existing is not None:
                    connection.execute(
                        "UPDATE alerts SET status = 'resolved', remind_at = NULL, updated_at = ? WHERE id = ?",
                        (_iso(now), existing["id"]),
                    )
            connection.execute(
                """
                INSERT INTO readings (device, percentage, charging, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(device) DO UPDATE SET
                    percentage = excluded.percentage,
                    charging = excluded.charging,
                    updated_at = excluded.updated_at
                """,
                (device, percentage, int(charging), _iso(now)),
            )
            connection.commit()
    def act(self, alert_id: str, action: str) -> dict[str, Any]:
        if action not in {"snooze", "dismiss", "remind"}:
            raise ValueError("Action must be 'snooze' or 'dismiss'.")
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
                    "SELECT percentage, charging FROM readings WHERE device = ?",
                    (alert["device"],),
                ).fetchone()
                settings = connection.execute(
                    "SELECT low_threshold, full_threshold FROM settings WHERE singleton = 1"
                ).fetchone()
                still_applies = bool(
                    reading
                    and (
                        (
                            alert["kind"] == "low"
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

