import asyncio
import logging
from typing import Callable

import psutil

from .state import BatteryState

logger = logging.getLogger(__name__)


def read_windows_battery() -> tuple[int | None, bool | None]:
    battery = psutil.sensors_battery()
    if battery is None:
        return None, None
    percentage = max(0, min(100, round(battery.percent)))
    charging = battery.power_plugged
    return percentage, charging


async def monitor_windows_battery(
    state: BatteryState,
    interval_seconds: float = 5.0,
    reader: Callable[[], tuple[int | None, bool | None]] = read_windows_battery,
) -> None:
    while True:
        try:
            percentage, charging = reader()
        except asyncio.CancelledError:
            raise
        except Exception:
            logger.exception("Windows battery monitor read failed")
            await state.update_windows(False, None, None)
        else:
            await state.update_windows(True, percentage, charging)
        await asyncio.sleep(interval_seconds)

