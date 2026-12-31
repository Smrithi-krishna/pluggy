import asyncio
import hmac
import ipaddress
import json
from urllib.parse import urlparse
from contextlib import asynccontextmanager
from json import JSONDecodeError

from fastapi import Depends, FastAPI, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware
from pydantic import ValidationError

from .models import BatteryUpdate, HealthStatus, PluggyAction, PluggySettingsUpdate
from .monitor import monitor_windows_battery
from .pluggy import PluggyService
from .security import PairingSecurity
from .state import BatteryState

pluggy = PluggyService()
security = PairingSecurity(pluggy.database_path.with_name("pairing-token"))
state = BatteryState(pluggy)


async def require_pairing_token(request: Request) -> None:
    provided = request.headers.get("authorization", "")
    expected = f"Bearer {security.token}"
    if not hmac.compare_digest(provided.encode("utf-8"), expected.encode("utf-8")):
        raise HTTPException(status_code=401, detail="A valid VoltBuddy pairing token is required.")


@asynccontextmanager
async def lifespan(_: FastAPI):
    print("VoltBuddy pairing token is available from /api/pairing-token on this computer.")
    monitor_task = asyncio.create_task(monitor_windows_battery(state))
    reminder_task = asyncio.create_task(reminder_loop())
    try:
        yield
    finally:
        for task in (monitor_task, reminder_task):
            task.cancel()
        await asyncio.gather(monitor_task, reminder_task, return_exceptions=True)


async def reminder_loop() -> None:
    while True:
        if pluggy.remind_due():
            await state.broadcast()
        await asyncio.sleep(1)


app = FastAPI(title="VoltBuddy API", version="1.0.0", lifespan=lifespan)
app.add_middleware(
    CORSMiddleware,
    allow_origins=[
        "http://localhost:5173",
        "http://127.0.0.1:5173",
    ],
    allow_methods=["GET", "POST", "PUT"],
    allow_headers=["*"],
)


@app.get("/health", response_model=HealthStatus)
async def health() -> HealthStatus:
    return HealthStatus(status="ok")


@app.get("/api/pairing-token")
async def get_pairing_token(request: Request) -> dict:
    client_host = request.client.host if request.client else ""
    try:
        client_ip = ipaddress.ip_address(client_host)
        mapped_ip = getattr(client_ip, "ipv4_mapped", None)
        loopback = client_ip.is_loopback or bool(mapped_ip and mapped_ip.is_loopback)
    except ValueError:
        loopback = False
    host = request.headers.get("host", "").rsplit(":", 1)[0].strip("[]").lower()
    local_hosts = {"localhost", "127.0.0.1", "::1"}
    origin = request.headers.get("origin")
    origin_is_local = True
    if origin:
        parsed_origin = urlparse(origin)
        origin_is_local = parsed_origin.scheme in {"http", "https"} and parsed_origin.hostname in local_hosts
    if not loopback or host not in local_hosts or not origin_is_local:
        raise HTTPException(status_code=403, detail="Pairing token can only be read locally.")
    return {"token": security.token}


@app.get("/api/status")
async def get_status(_: None = Depends(require_pairing_token)) -> dict:
    return state.snapshot()


@app.put("/api/buddy/settings")
@app.put("/api/pluggy/settings")
async def update_pluggy_settings(
    settings: PluggySettingsUpdate,
    _: None = Depends(require_pairing_token),
) -> dict:
    current = pluggy.get_settings()
    result = pluggy.update_settings(
        settings.low_threshold,
        settings.full_threshold,
        settings.notifications_enabled
        if settings.notifications_enabled is not None
        else current["notifications_enabled"],
        settings.sound_enabled
        if settings.sound_enabled is not None
        else current["sound_enabled"],
        settings.intensity if settings.intensity is not None else current["intensity"],
    )
    await state.broadcast()
    return result


@app.post("/api/buddy/action")
@app.post("/api/pluggy/action")
async def pluggy_action(
    action: PluggyAction,
    _: None = Depends(require_pairing_token),
) -> dict:
    try:
        result = pluggy.act(action.alert_id, action.action)
    except ValueError as error:
        raise HTTPException(status_code=409, detail=str(error)) from error
    await state.broadcast()
    return result


@app.websocket("/ws/dashboard")
async def dashboard_socket(websocket: WebSocket) -> None:
    protocols = {
        protocol.strip()
        for protocol in websocket.headers.get("sec-websocket-protocol", "").split(",")
    }
    if f"token.{security.token}" not in protocols:
        await websocket.close(code=4401, reason="VoltBuddy pairing token required")
        return
    await websocket.accept(subprotocol="voltbuddy-v1")
    state.dashboard_clients.add(websocket)
    await websocket.send_json(state.snapshot())
    try:
        while True:
            await websocket.receive_text()
    except WebSocketDisconnect:
        state.dashboard_clients.discard(websocket)


@app.websocket("/ws/android")
async def android_socket(websocket: WebSocket) -> None:
    provided = websocket.headers.get("authorization", "")
    expected = f"Bearer {security.token}"
    if not hmac.compare_digest(provided.encode("utf-8"), expected.encode("utf-8")):
        await websocket.close(code=4401, reason="VoltBuddy pairing token required")
        return
    await websocket.accept()
    await state.set_android_connected(True)
    state.android_clients.add(websocket)
    try:
        while True:
            try:
                raw_message = await websocket.receive_text()
                message = json.loads(raw_message)
                if isinstance(message, dict) and message.get("type") == "heartbeat":
                    await state.touch_android()
                    continue
                if isinstance(message, dict) and message.get("type") == "action":
                    action = PluggyAction.model_validate(message)
                    pluggy.act(action.alert_id, action.action)
                    await websocket.send_json({"type": "ack", "received": True})
                    await state.broadcast()
                    continue
                update = BatteryUpdate.model_validate(message)
            except (JSONDecodeError, ValidationError, ValueError):
                await websocket.send_json(
                    {
                        "type": "error",
                        "message": "Expected a battery update or Pluggy action.",
                    }
                )
                continue
            await websocket.send_json({"type": "ack", "received": True})
            await state.update_android(update.percentage, update.charging)
    except WebSocketDisconnect:
        pass
    finally:
        state.android_clients.discard(websocket)
        await state.set_android_connected(bool(state.android_clients))

