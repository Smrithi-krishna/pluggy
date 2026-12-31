import os
import secrets
from pathlib import Path


class PairingSecurity:
    def __init__(self, state_path: str | Path, token: str | None = None) -> None:
        configured = token or os.environ.get("VOLTBUDDY_PAIRING_TOKEN")
        if configured and len(configured) < 32:
            raise ValueError("VOLTBUDDY_PAIRING_TOKEN must contain at least 32 characters.")
        self._token = configured or self._load_or_create(Path(state_path))

    @property
    def token(self) -> str:
        return self._token

    @staticmethod
    def _load_or_create(path: Path) -> str:
        path.parent.mkdir(parents=True, exist_ok=True)
        try:
            token = path.read_text(encoding="utf-8").strip()
            if len(token) < 32:
                raise ValueError(f"Pairing token file at {path} is invalid; remove it and restart VoltBuddy.")
            return token
        except FileNotFoundError:
            token = secrets.token_urlsafe(32)
            try:
                with path.open("x", encoding="utf-8") as token_file:
                    token_file.write(token)
            except FileExistsError:
                return path.read_text(encoding="utf-8").strip()
            return token
