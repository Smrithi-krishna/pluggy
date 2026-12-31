from datetime import datetime, timezone
from typing import Literal, Optional

from pydantic import BaseModel, Field, model_validator


def utc_now() -> datetime:
    return datetime.now(timezone.utc)


class BatteryUpdate(BaseModel):
    percentage: int = Field(ge=0, le=100, strict=True)
    charging: bool = Field(strict=True)


class PluggySettingsUpdate(BaseModel):
    low_threshold: int = Field(ge=1, le=99, strict=True)
    full_threshold: int = Field(ge=50, le=100, strict=True)
    notifications_enabled: bool | None = Field(default=None, strict=True)
    sound_enabled: bool | None = Field(default=None, strict=True)
    intensity: Literal["quiet", "balanced", "playful"] | None = None

    @model_validator(mode="after")
    def full_threshold_above_low(self) -> "PluggySettingsUpdate":
        if self.full_threshold <= self.low_threshold:
            raise ValueError("Fully-charged threshold must be greater than low-battery threshold.")
        return self


class PluggyAction(BaseModel):
    alert_id: str = Field(min_length=1, max_length=64)
    action: Literal["snooze", "dismiss", "remind"]


class DeviceBattery(BaseModel):
    connected: bool
    percentage: Optional[int] = None
    charging: Optional[bool] = None
    updated_at: Optional[datetime] = None
    reading_at: Optional[datetime] = None
    seen_at: Optional[datetime] = None


class BatteryStatus(BaseModel):
    android: DeviceBattery
    windows: DeviceBattery
    updated_at: datetime


class HealthStatus(BaseModel):
    status: str

