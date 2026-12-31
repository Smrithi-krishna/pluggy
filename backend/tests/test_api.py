import asyncio
import sqlite3
from datetime import datetime, timedelta, timezone

import pytest
from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

from backend.app import main
from backend.app.pluggy import PluggyService
from backend.app import monitor
from backend.app.security import PairingSecurity
from backend.app.state import BatteryState


@pytest.fixture(autouse=True)
def isolate_pluggy_store(tmp_path, monkeypatch) -> None:
    service = PluggyService(tmp_path / "pluggy.sqlite3")
    monkeypatch.setattr(
        main,
        "security",
        PairingSecurity(tmp_path / "pairing-token"),
    )
    monkeypatch.setattr(main, "pluggy", service)
    monkeypatch.setattr(main, "state", BatteryState(service))


def backend_client() -> TestClient:
    return TestClient(
        main.app,
        headers={"Authorization": f"Bearer {main.security.token}"},
    )


def websocket_headers() -> dict[str, str]:
    return {"Authorization": f"Bearer {main.security.token}"}


def dashboard_protocols() -> list[str]:
    return ["voltbuddy-v1", f"token.{main.security.token}"]


def _set_device_timestamp(service: PluggyService, column: str, minutes: int) -> None:
    old = (datetime.now(timezone.utc) - timedelta(minutes=minutes)).isoformat()
    with sqlite3.connect(service.database_path) as connection:
        connection.execute(f"UPDATE readings SET {column} = ? WHERE device = 'android'", (old,))


def age_reading_at(service: PluggyService, device: str, minutes: int) -> None:
    _set_device_timestamp(service, "reading_at", minutes)


def age_seen_at(service: PluggyService, device: str, minutes: int) -> None:
    _set_device_timestamp(service, "seen_at", minutes)


def make_reminder_due(service: PluggyService, alert_id: str) -> None:
    with sqlite3.connect(service.database_path) as connection:
        connection.execute(
            "UPDATE alerts SET remind_at = '2000-01-01T00:00:00+00:00' WHERE id = ?", (alert_id,)
        )


def test_health_and_status_endpoint() -> None:
    with backend_client() as client:
        assert client.get("/health").json() == {"status": "ok"}
        response = client.get("/api/status")
    assert response.status_code == 200
    data = response.json()
    assert data["android"]["connected"] is False
    assert data["android"]["percentage"] is None
    assert data["pluggy"]["name"] == "Pluggy"
    assert data["buddy"]["name"] == "Pluggy"


def test_android_websocket_validates_updates_and_broadcasts() -> None:
    with backend_client() as client:
        with client.websocket_connect("/ws/dashboard", subprotocols=dashboard_protocols()) as dashboard:
            initial = dashboard.receive_json()
            assert initial["android"]["connected"] is False
            with client.websocket_connect("/ws/android", headers=websocket_headers()) as android:
                connected = dashboard.receive_json()
                assert connected["android"]["connected"] is True
                android.send_json({"percentage": 73, "charging": True})
                update = dashboard.receive_json()
                assert update["android"]["percentage"] == 73
                assert update["android"]["charging"] is True
                assert android.receive_json() == {"type": "ack", "received": True}


def test_android_websocket_rejects_out_of_range_percentage() -> None:
    with backend_client() as client:
        with client.websocket_connect("/ws/android", headers=websocket_headers()) as android:
            android.send_json({"percentage": 101, "charging": False})
            assert android.receive_json()["type"] == "error"
            assert client.get("/api/status").json()["android"]["percentage"] is None


def test_android_websocket_rejects_coerced_charging_values() -> None:
    with backend_client() as client:
        with client.websocket_connect("/ws/android", headers=websocket_headers()) as android:
            android.send_json({"percentage": 82, "charging": "true"})
            assert android.receive_json()["type"] == "error"
            assert client.get("/api/status").json()["android"]["percentage"] is None


def test_android_disconnect_updates_connection_state() -> None:
    with backend_client() as client:
        with client.websocket_connect("/ws/android", headers=websocket_headers()):
            assert client.get("/api/status").json()["android"]["connected"] is True
        assert client.get("/api/status").json()["android"]["connected"] is False


def test_windows_battery_reader_returns_percentage_and_plugged_state(monkeypatch) -> None:
    class Battery:
        percent = 64.6
        power_plugged = True

    monkeypatch.setattr(monitor.psutil, "sensors_battery", lambda: Battery())
    assert monitor.read_windows_battery() == (65, True)


def test_windows_battery_reader_keeps_missing_sensor_and_unknown_plug_state(monkeypatch) -> None:
    class Battery:
        percent = 41.2
        power_plugged = None

    monkeypatch.setattr(monitor.psutil, "sensors_battery", lambda: None)
    assert monitor.read_windows_battery() == (None, None)

    monkeypatch.setattr(monitor.psutil, "sensors_battery", lambda: Battery())
    assert monitor.read_windows_battery() == (41, None)


def test_windows_monitor_survives_unexpected_reader_exception(tmp_path) -> None:
    service = PluggyService(tmp_path / "monitor.sqlite3")
    battery_state = BatteryState(service)
    calls = 0

    def reader() -> tuple[int | None, bool | None]:
        nonlocal calls
        calls += 1
        if calls == 1:
            raise ValueError("unexpected sensor failure")
        raise asyncio.CancelledError()

    with pytest.raises(asyncio.CancelledError):
        asyncio.run(monitor.monitor_windows_battery(battery_state, 0, reader))
    assert battery_state.windows.connected is False


def test_broadcast_removes_client_that_raises_unexpected_exception(tmp_path) -> None:
    class BrokenClient:
        async def send_json(self, message) -> None:
            raise ValueError("socket failed")

    service = PluggyService(tmp_path / "broadcast.sqlite3")
    battery_state = BatteryState(service)
    client = BrokenClient()
    battery_state.dashboard_clients.add(client)
    asyncio.run(battery_state.broadcast())
    assert client not in battery_state.dashboard_clients


def test_android_low_battery_crossing_alert_is_broadcast_to_windows() -> None:
    with backend_client() as client:
        with client.websocket_connect("/ws/dashboard", subprotocols=dashboard_protocols()) as dashboard:
            dashboard.receive_json()
            with client.websocket_connect("/ws/android", headers=websocket_headers()) as android:
                dashboard.receive_json()
                android.send_json({"percentage": 42, "charging": False})
                first = dashboard.receive_json()
                android.receive_json()
                assert first["buddy"]["alerts"] == []

                android.send_json({"percentage": 19, "charging": False})
                update = dashboard.receive_json()
                assert update["buddy"]["alerts"][0]["device"] == "android"
                assert update["buddy"]["alerts"][0]["kind"] == "low"
                assert update["buddy"]["alerts"][0]["expression"] == "concerned"
                assert update["buddy"]["alerts"][0]["percentage"] == 19
                android.receive_json()


def test_snooze_action_synchronizes_to_dashboard_and_android() -> None:
    with backend_client() as client:
        with client.websocket_connect("/ws/dashboard", subprotocols=dashboard_protocols()) as dashboard:
            dashboard.receive_json()
            with client.websocket_connect("/ws/android", headers=websocket_headers()) as android:
                dashboard.receive_json()
                android.send_json({"percentage": 18, "charging": False})
                android.receive_json()
                alert_state = dashboard.receive_json()
                android.receive_json()
                alert_id = alert_state["buddy"]["alerts"][0]["id"]

                android.send_json({
                    "type": "action",
                    "action": "snooze",
                    "alert_id": alert_id,
                })
                assert android.receive_json() == {"type": "ack", "received": True}
                dashboard_state = dashboard.receive_json()
                android_state = android.receive_json()
                assert dashboard_state["buddy"]["alerts"][0]["status"] == "snoozed"
                assert android_state["type"] == "sync"
                assert android_state["data"]["buddy"]["alerts"][0]["status"] == "snoozed"


def test_threshold_settings_validate_and_persist(tmp_path) -> None:
    store = PluggyService(tmp_path / "settings.sqlite3")
    assert store.get_settings() == {
        "low_threshold": 20,
        "full_threshold": 100,
        "notifications_enabled": True,
        "sound_enabled": True,
        "intensity": "balanced",
    }
    assert store.update_settings(15, 95) == {
        "low_threshold": 15,
        "full_threshold": 95,
        "notifications_enabled": True,
        "sound_enabled": True,
        "intensity": "balanced",
    }
    with pytest.raises(ValueError):
        store.update_settings(95, 50)
    assert PluggyService(tmp_path / "settings.sqlite3").get_settings() == {
        "low_threshold": 15,
        "full_threshold": 95,
        "notifications_enabled": True,
        "sound_enabled": True,
        "intensity": "balanced",
    }


def test_settings_api_synchronizes_valid_thresholds_and_rejects_invalid_pair() -> None:
    with backend_client() as client:
        response = client.put("/api/pluggy/settings", json={
            "low_threshold": 15,
            "full_threshold": 95,
        })
        assert response.status_code == 200
        assert response.json() == {
            "low_threshold": 15,
            "full_threshold": 95,
            "notifications_enabled": True,
            "sound_enabled": True,
            "intensity": "balanced",
        }
        invalid = client.put("/api/pluggy/settings", json={
            "low_threshold": 95,
            "full_threshold": 95,
        })
        assert invalid.status_code == 422


def test_settings_api_preserves_existing_preferences_for_legacy_threshold_update() -> None:
    with backend_client() as client:
        saved = client.put(
            "/api/pluggy/settings",
            json={
                "low_threshold": 15,
                "full_threshold": 95,
                "notifications_enabled": False,
                "sound_enabled": False,
                "intensity": "quiet",
            },
        )
        assert saved.status_code == 200
        legacy = client.put(
            "/api/pluggy/settings",
            json={"low_threshold": 10, "full_threshold": 90},
        )
        assert legacy.status_code == 200
        assert legacy.json()["notifications_enabled"] is False
        assert legacy.json()["sound_enabled"] is False
        assert legacy.json()["intensity"] == "quiet"


def test_api_requires_pairing_token_and_limits_token_discovery_to_loopback() -> None:
    with TestClient(main.app, client=("127.0.0.1", 12345), headers={"Host": "localhost:8000"}) as local_client:
        token = local_client.get("/api/pairing-token")
        assert token.status_code == 200
        assert len(token.json()["token"]) >= 32
        assert local_client.get("/api/status").status_code == 401
        assert local_client.get(
            "/api/status",
            headers={"Authorization": f"Bearer {'x' * 32}"},
        ).status_code == 401
        authenticated = local_client.get(
            "/api/status",
            headers={"Authorization": f"Bearer {token.json()['token']}"},
        )
        assert authenticated.status_code == 200

    with TestClient(main.app, client=("192.0.2.10", 12345), headers={"Host": "localhost:8000"}) as network_client:
        assert network_client.get("/api/pairing-token").status_code == 403


def test_pairing_token_rejects_rebinding_host_and_origin() -> None:
    with TestClient(main.app, client=("127.0.0.1", 12345)) as client:
        assert client.get("/api/pairing-token", headers={"Host": "attacker.example"}).status_code == 403
        assert client.get(
            "/api/pairing-token",
            headers={"Host": "localhost:8000", "Origin": "http://attacker.example"},
        ).status_code == 403
        assert client.get(
            "/api/pairing-token",
            headers={"Host": "localhost:8000", "Origin": "http://localhost:5173"},
        ).status_code == 200


def test_websockets_require_pairing_token() -> None:
    with TestClient(main.app) as client:
        with pytest.raises(WebSocketDisconnect) as dashboard_error:
            with client.websocket_connect("/ws/dashboard"):
                pass
        assert dashboard_error.value.code == 4401

        with pytest.raises(WebSocketDisconnect) as android_error:
            with client.websocket_connect("/ws/android"):
                pass
        assert android_error.value.code == 4401


def test_preferences_persist_across_service_restart(tmp_path) -> None:
    database = tmp_path / "preferences.sqlite3"
    store = PluggyService(database)
    store.update_settings(14, 92, False, False, "quiet")

    restarted = PluggyService(database)
    assert restarted.get_settings() == {
        "low_threshold": 14,
        "full_threshold": 92,
        "notifications_enabled": False,
        "sound_enabled": False,
        "intensity": "quiet",
    }


def test_snooze_persists_and_reminds_only_if_condition_still_applies(tmp_path) -> None:
    database = tmp_path / "reminders.sqlite3"
    store = PluggyService(database)
    store.record_battery("android", 50, False)
    store.record_battery("android", 18, False)
    alert = store.snapshot()["alerts"][0]

    snoozed = store.act(alert["id"], "snooze")
    assert snoozed["alerts"][0]["status"] == "snoozed"
    assert snoozed["alerts"][0]["remind_at"] is not None
    with sqlite3.connect(database) as connection:
        updated_at = connection.execute(
            "SELECT updated_at FROM alerts WHERE id = ?", (alert["id"],)
        ).fetchone()[0]
    delta = datetime.fromisoformat(snoozed["alerts"][0]["remind_at"]) - datetime.fromisoformat(updated_at)
    assert delta.total_seconds() == 120
    with sqlite3.connect(database) as connection:
        connection.execute(
            "UPDATE alerts SET remind_at = '2000-01-01T00:00:00+00:00' WHERE id = ?",
            (alert["id"],),
        )

    assert store.remind_due() is True
    assert store.snapshot()["alerts"][0]["status"] == "active"

    store.act(alert["id"], "snooze")
    with sqlite3.connect(database) as connection:
        connection.execute(
            "UPDATE alerts SET remind_at = '2000-01-01T00:00:00+00:00' WHERE id = ?",
            (alert["id"],),
        )
    store.record_battery("android", 24, False)
    assert store.remind_due() is False
    assert store.snapshot()["alerts"] == []


def test_remind_action_is_persistent_and_realerts_after_two_minutes(tmp_path) -> None:
    database = tmp_path / "remind-action.sqlite3"
    store = PluggyService(database)
    store.record_battery("android", 21, False)
    store.record_battery("android", 20, False)
    alert_id = store.snapshot()["alerts"][0]["id"]
    reminding = store.act(alert_id, "remind")
    assert reminding["alerts"][0]["status"] == "reminding"

    with sqlite3.connect(database) as connection:
        connection.execute(
            "UPDATE alerts SET remind_at = '2000-01-01T00:00:00+00:00' WHERE id = ?",
            (alert_id,),
        )
    assert store.remind_due() is True
    assert store.snapshot()["alerts"][0]["status"] == "active"


def test_dismissed_condition_does_not_repeat_until_crossed_again(tmp_path) -> None:
    store = PluggyService(tmp_path / "dismiss.sqlite3")
    store.record_battery("android", 25, False)
    store.record_battery("android", 19, False)
    alert_id = store.snapshot()["alerts"][0]["id"]
    store.act(alert_id, "dismiss")
    store.record_battery("android", 17, False)
    assert store.snapshot()["alerts"] == []

    store.record_battery("android", 25, False)
    with sqlite3.connect(store.database_path) as connection:
        assert connection.execute("SELECT status FROM alerts WHERE id = ?", (alert_id,)).fetchone()[0] == "resolved"
    store.record_battery("android", 19, False)
    assert len(store.snapshot()["alerts"]) == 1
    assert store.snapshot()["alerts"][0]["id"] != alert_id


def test_fully_charged_alert_requires_charging_state(tmp_path) -> None:
    store = PluggyService(tmp_path / "full.sqlite3")
    store.update_settings(20, 90)
    store.record_battery("windows", 92, False)
    assert store.snapshot()["alerts"] == []
    store.record_battery("windows", 92, True)
    alert = store.snapshot()["alerts"][0]
    assert alert["kind"] == "full"
    assert alert["expression"] == "happy"


def test_threshold_change_uses_last_known_reading_of_connected_idle_phone(tmp_path) -> None:
    store = PluggyService(tmp_path / "threshold-change.sqlite3")
    store.record_battery("android", 30, False)
    age_reading_at(store, "android", minutes=20)
    store.touch_connection("android")  # heartbeat keeps the connection fresh
    assert store.snapshot()["alerts"] == []
    store.update_settings(35, 100)
    alerts = store.snapshot()["alerts"]
    assert len(alerts) == 1
    assert alerts[0]["kind"] == "low"


def test_threshold_change_does_not_use_expired_connection(tmp_path) -> None:
    store = PluggyService(tmp_path / "expired-threshold.sqlite3")
    store.record_battery("android", 30, False)
    age_seen_at(store, "android", minutes=20)
    store.update_settings(35, 100)
    assert store.snapshot()["alerts"] == []
    with sqlite3.connect(store.database_path) as connection:
        assert connection.execute("SELECT connected FROM readings WHERE device = 'android'").fetchone()[0] == 0


def test_identical_readings_do_not_touch_active_alert(tmp_path) -> None:
    store = PluggyService(tmp_path / "dedupe-updated-at.sqlite3")
    store.record_battery("android", 18, False)
    alert = store.snapshot()["alerts"][0]
    with sqlite3.connect(store.database_path) as connection:
        connection.execute("UPDATE alerts SET updated_at = '2000-01-01T00:00:00+00:00' WHERE id = ?", (alert["id"],))
    store.record_battery("android", 18, False)
    with sqlite3.connect(store.database_path) as connection:
        updated_at = connection.execute("SELECT updated_at FROM alerts WHERE id = ?", (alert["id"],)).fetchone()[0]
    assert updated_at == "2000-01-01T00:00:00+00:00"


def test_disconnected_reading_cannot_reactivate_due_reminder(tmp_path) -> None:
    store = PluggyService(tmp_path / "stale-reading.sqlite3")
    store.record_battery("android", 18, False)
    alert_id = store.snapshot()["alerts"][0]["id"]
    store.act(alert_id, "snooze")
    store.mark_disconnected("android")
    with sqlite3.connect(store.database_path) as connection:
        connection.execute("UPDATE alerts SET remind_at = '2000-01-01T00:00:00+00:00' WHERE id = ?", (alert_id,))
    assert store.remind_due() is True
    assert store.snapshot()["alerts"] == []


def test_idle_phone_with_unchanged_battery_still_triggers_due_reminder(tmp_path) -> None:
    store = PluggyService(tmp_path / "idle-phone-reminder.sqlite3")
    store.record_battery("android", 18, False)
    alert_id = store.snapshot()["alerts"][0]["id"]
    store.act(alert_id, "snooze")
    age_reading_at(store, "android", minutes=20)  # battery unchanged for 20 minutes
    store.touch_connection("android")             # heartbeats keep the connection live
    make_reminder_due(store, alert_id)
    assert store.remind_due() is True
    assert store.snapshot()["alerts"][0]["status"] == "active"


def test_heartbeat_refreshes_connection_without_changing_reading_or_alerts(tmp_path) -> None:
    store = PluggyService(tmp_path / "heartbeat.sqlite3")
    store.record_battery("android", 18, False)
    alert = store.snapshot()["alerts"][0]
    old_reading_at = "2000-01-01T00:00:00+00:00"
    with sqlite3.connect(store.database_path) as connection:
        connection.execute("UPDATE readings SET reading_at = ?, seen_at = ?", (old_reading_at, old_reading_at))
        connection.execute("UPDATE alerts SET updated_at = '2000-01-01T00:00:00+00:00'")
    store.touch_connection("android")
    with sqlite3.connect(store.database_path) as connection:
        reading_at, seen_at, percentage = connection.execute(
            "SELECT reading_at, seen_at, percentage FROM readings WHERE device = 'android'"
        ).fetchone()
        alert_updated = connection.execute("SELECT updated_at FROM alerts").fetchone()[0]
        alert_count = connection.execute("SELECT COUNT(*) FROM alerts").fetchone()[0]
    assert reading_at == old_reading_at
    assert percentage == 18
    assert seen_at != old_reading_at
    assert alert_updated == "2000-01-01T00:00:00+00:00"
    assert alert_count == 1
    assert store.snapshot()["alerts"][0]["id"] == alert["id"]


def test_heartbeat_without_battery_reading_creates_no_reading(tmp_path) -> None:
    store = PluggyService(tmp_path / "heartbeat-empty.sqlite3")
    store.touch_connection("android")
    with sqlite3.connect(store.database_path) as connection:
        assert connection.execute("SELECT COUNT(*) FROM readings").fetchone()[0] == 0
    assert store.snapshot()["alerts"] == []


def test_missing_heartbeats_expire_connection_for_reminders(tmp_path) -> None:
    store = PluggyService(tmp_path / "expired-heartbeat.sqlite3")
    store.record_battery("android", 18, False)
    alert_id = store.snapshot()["alerts"][0]["id"]
    store.act(alert_id, "snooze")
    age_seen_at(store, "android", minutes=16)
    make_reminder_due(store, alert_id)
    assert store.remind_due() is True
    assert store.snapshot()["alerts"] == []
    with sqlite3.connect(store.database_path) as connection:
        assert connection.execute("SELECT connected FROM readings").fetchone()[0] == 0


def test_heartbeat_after_restart_restores_connection(tmp_path) -> None:
    database = tmp_path / "restart-heartbeat.sqlite3"
    original = PluggyService(database)
    original.record_battery("android", 18, False)
    alert_id = original.snapshot()["alerts"][0]["id"]
    original.act(alert_id, "snooze")
    restarted = PluggyService(database)
    with sqlite3.connect(database) as connection:
        assert connection.execute("SELECT connected FROM readings").fetchone()[0] == 0
    restarted.touch_connection("android")
    make_reminder_due(restarted, alert_id)
    assert restarted.remind_due() is True
    assert restarted.snapshot()["alerts"][0]["status"] == "active"


def test_websocket_heartbeat_is_processed_without_reading_or_ack(tmp_path) -> None:
    with backend_client() as client:
        with client.websocket_connect("/ws/android", headers=websocket_headers()) as android:
            android.send_json({"percentage": 18, "charging": False})
            assert android.receive_json() == {"type": "ack", "received": True}
            assert android.receive_json()["type"] == "sync"  # broadcast from the battery update
            with sqlite3.connect(main.pluggy.database_path) as connection:
                before = connection.execute("SELECT reading_at FROM readings WHERE device = 'android'").fetchone()[0]
                connection.execute("UPDATE readings SET seen_at = '2000-01-01T00:00:00+00:00'")
            android.send_json({"type": "heartbeat"})
            # The loop handles messages in order, so the next error response proves the heartbeat was processed.
            android.send_json({"percentage": 101, "charging": False})
            assert android.receive_json()["type"] == "error"
            with sqlite3.connect(main.pluggy.database_path) as connection:
                after_reading_at, seen_at = connection.execute(
                    "SELECT reading_at, seen_at FROM readings WHERE device = 'android'"
                ).fetchone()
    assert after_reading_at == before
    assert seen_at != "2000-01-01T00:00:00+00:00"
    assert main.state.android.seen_at is not None


def test_backend_restart_marks_previous_readings_disconnected(tmp_path) -> None:
    database = tmp_path / "restart.sqlite3"
    original = PluggyService(database)
    original.record_battery("android", 18, False)
    original.act(original.snapshot()["alerts"][0]["id"], "snooze")
    with sqlite3.connect(database) as connection:
        connection.execute("UPDATE alerts SET remind_at = '2000-01-01T00:00:00+00:00'")
    restarted = PluggyService(database)
    with sqlite3.connect(database) as connection:
        assert connection.execute("SELECT connected FROM readings WHERE device = 'android'").fetchone()[0] == 0
    assert restarted.remind_due() is True
    assert restarted.snapshot()["alerts"] == []


def test_expired_connection_cannot_trigger_reminder_even_if_connection_flag_survives(tmp_path) -> None:
    store = PluggyService(tmp_path / "expired-reminder.sqlite3")
    store.record_battery("android", 18, False)
    alert_id = store.snapshot()["alerts"][0]["id"]
    store.act(alert_id, "snooze")
    age_seen_at(store, "android", minutes=20)
    with sqlite3.connect(store.database_path) as connection:
        connection.execute("UPDATE readings SET connected = 1")
    make_reminder_due(store, alert_id)
    assert store.remind_due() is True
    assert store.snapshot()["alerts"] == []


def test_idle_and_explicit_disconnect_are_distinct_for_reminders(tmp_path) -> None:
    idle = PluggyService(tmp_path / "idle.sqlite3")
    idle.record_battery("android", 18, False)
    idle_alert = idle.snapshot()["alerts"][0]["id"]
    idle.act(idle_alert, "snooze")
    with sqlite3.connect(idle.database_path) as connection:
        connection.execute("UPDATE alerts SET remind_at = '2000-01-01T00:00:00+00:00' WHERE id = ?", (idle_alert,))
    assert idle.remind_due() is True
    assert idle.snapshot()["alerts"][0]["status"] == "active"

    disconnected = PluggyService(tmp_path / "disconnected.sqlite3")
    disconnected.record_battery("android", 18, False)
    disconnected_alert = disconnected.snapshot()["alerts"][0]["id"]
    disconnected.act(disconnected_alert, "snooze")
    disconnected.mark_disconnected("android")
    with sqlite3.connect(disconnected.database_path) as connection:
        connection.execute("UPDATE alerts SET remind_at = '2000-01-01T00:00:00+00:00' WHERE id = ?", (disconnected_alert,))
    assert disconnected.remind_due() is True
    assert disconnected.snapshot()["alerts"] == []


def test_silent_phone_for_five_minutes_does_not_reactivate_due_reminder(tmp_path) -> None:
    store = PluggyService(tmp_path / "silent-reminder.sqlite3")
    store.record_battery("android", 18, False)
    alert_id = store.snapshot()["alerts"][0]["id"]
    store.act(alert_id, "snooze")
    age_seen_at(store, "android", minutes=5)
    make_reminder_due(store, alert_id)
    assert store.remind_due() is False
    alert = store.snapshot()["alerts"][0]
    assert alert["status"] == "snoozed"
    assert alert["reminder_due"] is False
    with sqlite3.connect(store.database_path) as connection:
        assert connection.execute("SELECT connected FROM readings").fetchone()[0] == 1


def test_silent_phone_for_five_minutes_creates_no_alert_on_threshold_increase(tmp_path) -> None:
    store = PluggyService(tmp_path / "silent-threshold.sqlite3")
    store.record_battery("android", 30, False)
    age_seen_at(store, "android", minutes=5)
    store.update_settings(35, 100)
    assert store.snapshot()["alerts"] == []


def test_silent_phone_for_ten_minutes_creates_no_false_alert(tmp_path) -> None:
    store = PluggyService(tmp_path / "silent-ten.sqlite3")
    store.record_battery("android", 30, False)
    age_seen_at(store, "android", minutes=10)
    store.update_settings(35, 100)
    assert store.snapshot()["alerts"] == []
    with sqlite3.connect(store.database_path) as connection:
        assert connection.execute("SELECT connected FROM readings").fetchone()[0] == 1


def test_fresh_heartbeat_after_silence_evaluates_stored_reading_again(tmp_path) -> None:
    store = PluggyService(tmp_path / "resume-evaluates.sqlite3")
    store.record_battery("android", 30, False)
    age_seen_at(store, "android", minutes=5)
    store.update_settings(35, 100)
    assert store.snapshot()["alerts"] == []
    assert store.touch_connection("android") is True
    alerts = store.snapshot()["alerts"]
    assert len(alerts) == 1
    assert alerts[0]["kind"] == "low"
    assert alerts[0]["status"] == "active"


def test_silence_preserves_existing_alert_state(tmp_path) -> None:
    store = PluggyService(tmp_path / "silence-preserves.sqlite3")
    store.record_battery("android", 18, False)
    alert = store.snapshot()["alerts"][0]
    age_seen_at(store, "android", minutes=5)
    # A threshold drop would normally resolve this alert from the stale 18% reading.
    store.update_settings(10, 100)
    preserved = store.snapshot()["alerts"]
    assert len(preserved) == 1
    assert preserved[0]["id"] == alert["id"]
    assert preserved[0]["status"] == "active"
    # Once a heartbeat resumes, the stored reading is evaluated and the alert resolves.
    assert store.touch_connection("android") is True
    assert store.snapshot()["alerts"] == []


def test_heartbeat_after_silence_preserves_snoozed_alert_until_reminder_is_due(tmp_path) -> None:
    store = PluggyService(tmp_path / "silence-snooze.sqlite3")
    store.record_battery("android", 18, False)
    alert_id = store.snapshot()["alerts"][0]["id"]
    store.act(alert_id, "snooze")
    age_seen_at(store, "android", minutes=5)
    make_reminder_due(store, alert_id)
    assert store.remind_due() is False
    store.touch_connection("android")
    assert store.remind_due() is True
    assert store.snapshot()["alerts"][0]["status"] == "active"


def test_windows_poll_without_charging_state_keeps_connection_fresh(tmp_path) -> None:
    database = tmp_path / "windows-poll.sqlite3"
    store = PluggyService(database)
    store.record_battery("windows", 18, False)
    with sqlite3.connect(database) as connection:
        connection.execute(
            "UPDATE readings SET seen_at = ? WHERE device = 'windows'",
            ((datetime.now(timezone.utc) - timedelta(minutes=5)).isoformat(),),
        )
    state = BatteryState(store)
    asyncio.run(state.update_windows(True, 18, None))  # percentage known, plug state unknown
    with sqlite3.connect(database) as connection:
        connected, seen_at, percentage = connection.execute(
            "SELECT connected, seen_at, percentage FROM readings WHERE device = 'windows'"
        ).fetchone()
    assert connected == 1
    assert datetime.fromisoformat(seen_at) > datetime.now(timezone.utc) - timedelta(seconds=30)
    assert percentage == 18


def test_heartbeat_after_restart_updates_persistent_and_in_memory_state(tmp_path) -> None:
    database = tmp_path / "restart-state.sqlite3"
    original = PluggyService(database)
    original.record_battery("android", 18, False)
    restarted = PluggyService(database)
    with sqlite3.connect(database) as connection:
        assert connection.execute("SELECT connected FROM readings").fetchone()[0] == 0
        before_seen = connection.execute("SELECT seen_at FROM readings").fetchone()[0]
    state = BatteryState(restarted)
    asyncio.run(state.touch_android())
    with sqlite3.connect(database) as connection:
        connected, after_seen, percentage = connection.execute(
            "SELECT connected, seen_at, percentage FROM readings"
        ).fetchone()
    assert connected == 1
    assert after_seen >= before_seen
    assert percentage == 18
    assert state.android.connected is True
    assert state.android.seen_at is not None


def test_charging_suppresses_low_battery_alert_and_due_reminders(tmp_path) -> None:
    store = PluggyService(tmp_path / "charging-suppresses.sqlite3")
    store.record_battery("windows", 18, False)
    alerts = store.snapshot()["alerts"]
    assert len(alerts) == 1
    alert_id = alerts[0]["id"]

    # Snooze then plug in charger -> alert resolves and due reminder does not reactivate it.
    store.act(alert_id, "snooze")
    store.record_battery("windows", 18, True)
    assert store.snapshot()["alerts"] == []
    make_reminder_due(store, alert_id)
    assert store.remind_due() is False
    assert store.snapshot()["alerts"] == []

    # Even if a snoozed/reminding row existed when charging started, remind_due resolves it.
    store.record_battery("windows", 18, False)
    new_alert_id = store.snapshot()["alerts"][0]["id"]
    store.act(new_alert_id, "remind")
    with sqlite3.connect(store.database_path) as connection:
        connection.execute("UPDATE readings SET charging = 1 WHERE device = 'windows'")
    make_reminder_due(store, new_alert_id)
    assert store.remind_due() is True
    assert store.snapshot()["alerts"] == []


def test_unplugging_below_threshold_resumes_low_battery_alert_even_after_dismissal(tmp_path) -> None:
    store = PluggyService(tmp_path / "unplug-resume.sqlite3")
    store.record_battery("windows", 18, False)
    first_id = store.snapshot()["alerts"][0]["id"]
    store.act(first_id, "dismiss")
    assert store.snapshot()["alerts"] == []

    # Plugging in resolves the dismissed episode; unplugging while still low creates a fresh alert.
    store.record_battery("windows", 18, True)
    assert store.snapshot()["alerts"] == []
    store.record_battery("windows", 18, False)
    alerts = store.snapshot()["alerts"]
    assert len(alerts) == 1
    assert alerts[0]["id"] != first_id
    assert alerts[0]["status"] == "active"


def test_laptop_charging_does_not_suppress_phone_low_battery_alert(tmp_path) -> None:
    store = PluggyService(tmp_path / "independent-devices.sqlite3")
    store.record_battery("windows", 15, True)
    store.record_battery("android", 15, False)
    alerts = store.snapshot()["alerts"]
    assert len(alerts) == 1
    assert alerts[0]["device"] == "android"
    assert alerts[0]["kind"] == "low"


def test_threshold_21_at_20_percent_and_fluctuation_does_not_duplicate_or_bump_updated_at(tmp_path) -> None:
    store = PluggyService(tmp_path / "threshold-21.sqlite3")
    store.update_settings(19, 100)
    store.record_battery("windows", 20, False)
    assert store.snapshot()["alerts"] == []

    store.update_settings(21, 100)
    alerts = store.snapshot()["alerts"]
    assert len(alerts) == 1
    alert_id = alerts[0]["id"]
    original_updated_at = alerts[0]["updated_at"]

    # Fluctuating to 21% or 19% while still <= 21% updates percentage without creating a new alert or bumping updated_at.
    store.record_battery("windows", 21, False)
    store.record_battery("windows", 19, False)
    alerts_after = store.snapshot()["alerts"]
    assert len(alerts_after) == 1
    assert alerts_after[0]["id"] == alert_id
    assert alerts_after[0]["percentage"] == 19
    assert alerts_after[0]["updated_at"] == original_updated_at


def test_threshold_19_at_20_percent_then_drop_to_19_triggers_once(tmp_path) -> None:
    store = PluggyService(tmp_path / "threshold-19.sqlite3")
    store.record_battery("windows", 20, False)
    store.update_settings(19, 100)
    assert store.snapshot()["alerts"] == []

    store.record_battery("windows", 19, False)
    alerts = store.snapshot()["alerts"]
    assert len(alerts) == 1
    assert alerts[0]["percentage"] == 19


def test_threshold_change_ignores_charging_and_disconnected_devices(tmp_path) -> None:
    store = PluggyService(tmp_path / "threshold-charging-disconnected.sqlite3")
    store.record_battery("windows", 18, True)
    store.record_battery("android", 22, False)
    store.mark_disconnected("android")

    store.update_settings(25, 100)
    assert store.snapshot()["alerts"] == []
