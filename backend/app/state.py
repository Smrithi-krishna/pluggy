import asyncio
from typing import Any, Dict, Set

from fastapi import WebSocket, WebSocketDisconnect

from .pluggy import PluggyService
from .models import BatteryStatus, DeviceBattery, utc_now


class BatteryState:
    def __init__(self, pluggy: PluggyService) -> None:
        self.pluggy = pluggy
        self.android = DeviceBattery(connected=False)
        self.windows = DeviceBattery(connected=False)
        self.dashboard_clients: Set[WebSocket] = set()
        self.android_clients: Set[WebSocket] = set()
        self._lock = asyncio.Lock()

    def snapshot(self) -> Dict[str, Any]:
        status = BatteryStatus(
            android=self.android,
            windows=self.windows,
            updated_at=utc_now(),
        ).model_dump(mode="json")
        status["pluggy"] = self.pluggy.snapshot()
        status["buddy"] = status["pluggy"]
        return status

    async def set_android_connected(self, connected: bool) -> None:
        async with self._lock:
            if not connected:
                self.pluggy.mark_disconnected("android")
            update: dict[str, Any] = {"connected": connected, "updated_at": utc_now()}
            if connected:
                update["seen_at"] = utc_now()
            self.android = self.android.model_copy(update=update)
        await self.broadcast()

    async def touch_android(self) -> None:
        """Heartbeat: refresh connection freshness in memory and in the store.

        Broadcasts only when resuming a stale connection changed an alert.
        """
        async with self._lock:
            self.android = self.android.model_copy(
                update={"connected": True, "seen_at": utc_now()}
            )
            alerts_changed = self.pluggy.touch_connection("android")
        if alerts_changed:
            await self.broadcast()

    async def update_android(self, percentage: int, charging: bool) -> None:
        async with self._lock:
            now = utc_now()
            self.android = DeviceBattery(
                connected=True,
                percentage=percentage,
                charging=charging,
                updated_at=now,
                reading_at=now,
                seen_at=now,
            )
            self.pluggy.record_battery("android", percentage, charging)
        await self.broadcast()

    async def update_windows(
        self, connected: bool, percentage: int | None, charging: bool | None
    ) -> None:
        async with self._lock:
            self.windows = DeviceBattery(
                connected=connected,
                percentage=percentage,
                charging=charging,
                updated_at=utc_now(),
                reading_at=utc_now() if percentage is not None else self.windows.reading_at,
                seen_at=utc_now() if connected else self.windows.seen_at,
            )
            if percentage is not None and charging is not None:
                self.pluggy.record_battery("windows", percentage, charging)
            elif not connected:
                self.pluggy.mark_disconnected("windows")
            else:
                # Connected but without a full reading: still proof of life for freshness.
                self.pluggy.touch_connection("windows")
        await self.broadcast()

    async def broadcast(self) -> None:
        if not self.dashboard_clients and not self.android_clients:
            return
        message = self.snapshot()
        for clients, android in (
            (self.dashboard_clients, False),
            (self.android_clients, True),
        ):
            for client in tuple(clients):
                try:
                    await client.send_json(
                        {"type": "sync", "data": message} if android else message
                    )
                except Exception:
                    clients.discard(client)

