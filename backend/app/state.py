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
            self.android = self.android.model_copy(
                update={"connected": connected, "updated_at": utc_now()}
            )
        await self.broadcast()

    async def update_android(self, percentage: int, charging: bool) -> None:
        async with self._lock:
            self.android = DeviceBattery(
                connected=True,
                percentage=percentage,
                charging=charging,
                updated_at=utc_now(),
                reading_at=utc_now(),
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
            )
            if percentage is not None and charging is not None:
                self.pluggy.record_battery("windows", percentage, charging)
            elif not connected:
                self.pluggy.mark_disconnected("windows")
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

