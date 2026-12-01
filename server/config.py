from __future__ import annotations

import json
import logging
import secrets
from logging.handlers import RotatingFileHandler
from pathlib import Path
from typing import Any

BASE_DIR = Path(__file__).resolve().parent.parent
CONFIG_PATH = BASE_DIR / "config.json"
LOCAL_CONFIG_PATH = BASE_DIR / "config.local.json"
VERTEX_SA_LOCAL_PATH = BASE_DIR / "vertex_sa.local.json"
LOG_DIR = BASE_DIR / "logs"
CACHE_TTS_DIR = BASE_DIR / "cache" / "tts"
CACHE_MODELS_DIR = BASE_DIR / "cache" / "models"

DEFAULT_CONFIG: dict[str, Any] = {
    "host": "0.0.0.0",
    "port": 8792,
    "proxy": "",
    "poll_interval_sec": 2.5,
    "max_fleet": 12,
    "enable_local_audio": False,
    "alert_cooldown_sec": 90,
    "voice": {
        "voice_name": "zh-CN-YunjianNeural",
        "rate": "-3%",
        "pitch": "-4Hz",
        "quiet_hours_enabled": True,
        "quiet_start_hour": 1,
        "quiet_end_hour": 7,
    },
    "asr": {
        "model": "small",
        "device": "auto",
        "compute_type": "auto",
        "beam_size": 3,
    },
    "vertex": {
        "location": "global",
        "fallback_location": "us-central1",
        "model": "gemini-3-flash-preview",
        "tts_voice": "cmn-CN-Wavenet-B",
    },
}


def _deep_merge(base: dict[str, Any], override: dict[str, Any]) -> dict[str, Any]:
    out = dict(base)
    for k, v in (override or {}).items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k] = _deep_merge(out[k], v)
        else:
            out[k] = v
    return out


def setup_logging() -> logging.Logger:
    LOG_DIR.mkdir(parents=True, exist_ok=True)
    log_path = LOG_DIR / "commander.log"
    fmt = logging.Formatter("%(asctime)s | %(levelname)s | %(name)s | %(message)s")
    root = logging.getLogger()
    root.setLevel(logging.INFO)
    if not root.handlers:
        fh = RotatingFileHandler(log_path, maxBytes=2 * 1024 * 1024, backupCount=3, encoding="utf-8")
        fh.setFormatter(fmt)
        sh = logging.StreamHandler()
        sh.setFormatter(fmt)
        root.addHandler(fh)
        root.addHandler(sh)
    return logging.getLogger("jarvis.watch")


def load_settings() -> tuple[dict[str, Any], str]:
    """Load public config and private auth_token from config.local.json (never logged)."""
    if not CONFIG_PATH.is_file():
        CONFIG_PATH.write_text(
            json.dumps(DEFAULT_CONFIG, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        cfg = dict(DEFAULT_CONFIG)
    else:
        raw = json.loads(CONFIG_PATH.read_text(encoding="utf-8"))
        cfg = _deep_merge(DEFAULT_CONFIG, raw)

    local_data: dict[str, Any] = {}
    if LOCAL_CONFIG_PATH.is_file():
        local_data = json.loads(LOCAL_CONFIG_PATH.read_text(encoding="utf-8"))
    token = str(local_data.get("auth_token") or "").strip()
    if len(token) < 16:
        token = secrets.token_hex(16)
        local_data["auth_token"] = token
        LOCAL_CONFIG_PATH.write_text(
            json.dumps(local_data, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
    return cfg, token
