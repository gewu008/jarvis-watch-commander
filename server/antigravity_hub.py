from __future__ import annotations

import asyncio
import json
import logging
import os
import shutil
import sqlite3
import subprocess
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from typing import Any
from urllib.parse import unquote

import aiohttp

LOGGER = logging.getLogger("jarvis.watch.hub")


def _app_data_root() -> Path:
    env_dir = os.environ.get("ANTIGRAVITY_APP_DATA_DIR", "").strip()
    if env_dir:
        return Path(env_dir)
    return Path.home() / ".gemini" / "antigravity"


def _find_agentapi() -> str | None:
    hit = shutil.which("agentapi")
    if hit:
        return hit
    candidate = _app_data_root() / "bin" / "agentapi.bat"
    if candidate.is_file():
        return str(candidate)
    return None


@dataclass
class ConversationItem:
    conv_id: str
    title: str
    workspace_name: str
    run_state: str          # "running" | "idle"
    step_count: int
    last_modified_ms: int
    raw_summary: str = ""
    is_current_commander: bool = False
    extra: dict[str, Any] = field(default_factory=dict)

    def to_dict(self, idx: int) -> dict[str, Any]:
        return {
            "index": idx,
            "conv_id": self.conv_id,
            "title": self.title,
            "workspace": self.workspace_name,
            "run_state": self.run_state,
            "step_count": self.step_count,
            "last_modified_ms": self.last_modified_ms,
        }


def _clean_workspace_name(workspace_uris: str) -> str:
    if not workspace_uris:
        return ""
    first = str(workspace_uris).split(",")[0].strip().strip('[]" ')
    if first.startswith("file:///"):
        first = unquote(first[8:])
    p = Path(first)
    return p.name or first


def _parse_timestamp_ms(val: Any) -> int:
    if val is None or val == "":
        return 0
    if isinstance(val, (int, float)):
        v = int(val)
        return v * 1000 if 0 < v < 10_000_000_000 else v
    s = str(val).strip()
    if s.isdigit():
        v = int(s)
        return v * 1000 if 0 < v < 10_000_000_000 else v
    try:
        # Handle >6 subsecond digits (e.g., .4205644+00:00 -> .420564+00:00)
        import re
        norm = re.sub(r"\.(\d{6})\d+", r".\1", s.replace("Z", "+00:00"))
        return int(datetime.fromisoformat(norm).timestamp() * 1000)
    except Exception:
        return 0


def _read_jsonl_step_content(path: Path, target_step: int | None = None) -> tuple[str, int]:
    """Read the latest non-empty PLANNER_RESPONSE text from transcript.jsonl (fallback transcript_full.jsonl)."""
    if not path.is_file():
        return "", 0
    best_content = ""
    best_step = 0
    try:
        lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
    except Exception:
        return "", 0

    for line in reversed(lines):
        if not line.strip():
            continue
        try:
            obj = json.loads(line)
        except Exception:
            continue
        if target_step is not None and obj.get("step_index") != target_step:
            continue
        if obj.get("type") != "PLANNER_RESPONSE":
            continue
        content = str(obj.get("content") or "").strip()
        if not content:
            continue
        # Skip tool-only preamble thoughts unless nothing cleaner exists
        if obj.get("tool_calls") and best_content:
            continue
        best_step = int(obj.get("step_index") or 0)
        trunc = obj.get("truncated_fields") or []
        if "content" in trunc and target_step is None and path.name == "transcript.jsonl":
            full_path = path.with_name("transcript_full.jsonl")
            full_text, full_step = _read_jsonl_step_content(full_path, target_step=best_step)
            if full_text:
                return full_text, full_step
        return content, best_step
    return best_content, best_step


class AntigravityHub:
    """Official Antigravity ConversationService + agentapi + read-only DB bridge."""

    def __init__(self, max_fleet: int = 12) -> None:
        self.max_fleet = max_fleet
        self.app_data = _app_data_root()
        self.self_conv_id = os.environ.get("ANTIGRAVITY_CONVERSATION_ID", "").strip()

    @property
    def ls_address(self) -> str:
        return os.environ.get("ANTIGRAVITY_LS_ADDRESS", "").strip()

    @property
    def csrf_token(self) -> str:
        return os.environ.get("ANTIGRAVITY_CSRF_TOKEN", "").strip()

    async def _call_conversation_service(
        self,
        session: aiohttp.ClientSession,
        method: str,
        payload: dict[str, Any],
    ) -> dict[str, Any] | None:
        addr = self.ls_address
        csrf = self.csrf_token
        if not addr or not csrf:
            return None
        url = f"http://{addr}/product.v1.ConversationService/{method}"
        headers = {
            "Content-Type": "application/json",
            "Connect-Protocol-Version": "1",
            "x-antigravity-csrf-token": csrf,
        }
        try:
            async with session.post(url, json=payload, headers=headers, timeout=aiohttp.ClientTimeout(total=4)) as resp:
                if resp.status == 200:
                    return await resp.json()
                LOGGER.debug("ConversationService/%s returned HTTP %d", method, resp.status)
        except Exception as exc:
            LOGGER.debug("ConversationService/%s unavailable: %s", method, exc)
        return None

    def _read_summaries_db(self, limit: int = 20) -> dict[str, dict[str, Any]]:
        db_path = self.app_data / "conversation_summaries.db"
        if not db_path.is_file():
            return {}
        out: dict[str, dict[str, Any]] = {}
        try:
            conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True, timeout=2.0)
            conn.row_factory = sqlite3.Row
            rows = conn.execute(
                """
                SELECT conversation_id, title, step_count, last_modified_time,
                       workspace_uris, status, not_fully_idle, killed,
                       parent_conversation_id, raw_summary
                FROM conversation_summaries
                WHERE (parent_conversation_id IS NULL OR parent_conversation_id = '')
                  AND (killed IS NULL OR killed = 0)
                ORDER BY last_modified_time DESC
                LIMIT ?
                """,
                (limit,),
            ).fetchall()
            conn.close()
            for r in rows:
                out[str(r["conversation_id"])] = dict(r)
        except Exception as exc:
            LOGGER.warning("Failed to query conversation_summaries.db: %s", exc)
        return out

    async def list_fleet(self, session: aiohttp.ClientSession) -> list[ConversationItem]:
        db_rows = await asyncio.to_thread(self._read_summaries_db, max(self.max_fleet * 2, 24))
        api_res = await self._call_conversation_service(
            session,
            "ListConversations",
            {"pageSize": max(self.max_fleet * 2, 20), "includeArchived": False},
        )

        items: list[ConversationItem] = []
        seen: set[str] = set()

        if api_res and isinstance(api_res.get("conversations"), list):
            for c in api_res["conversations"]:
                cid = str(c.get("id") or "").strip()
                if not cid:
                    continue
                meta = c.get("metadata") or {}
                if meta.get("parentConversationId"):
                    continue
                ann = c.get("annotations") or {}
                state = c.get("state") or {}
                db_row = db_rows.get(cid) or {}
                raw_rs = str(state.get("runState") or "")
                run_state = "running" if "RUNNING" in raw_rs else "idle"
                title = str(ann.get("title") or db_row.get("title") or state.get("summary") or cid[:8]).strip()
                ws = _clean_workspace_name(str(db_row.get("workspace_uris") or ""))
                mod_ms = _parse_timestamp_ms(db_row.get("last_modified_time")) or _parse_timestamp_ms(state.get("updateTime"))
                items.append(
                    ConversationItem(
                        conv_id=cid,
                        title=title,
                        workspace_name=ws,
                        run_state=run_state,
                        step_count=int(db_row.get("step_count") or 0),
                        last_modified_ms=mod_ms,
                        raw_summary=str(state.get("summary") or db_row.get("raw_summary") or ""),
                        is_current_commander=(cid == self.self_conv_id),
                    )
                )
                seen.add(cid)

        # Supplement or fallback using local summaries DB
        for cid, row in db_rows.items():
            if cid in seen:
                continue
            status_str = str(row.get("status") or "").upper()
            nfi = int(row.get("not_fully_idle") or 0)
            run_state = "running" if ("RUNNING" in status_str or nfi == 1) else "idle"
            items.append(
                ConversationItem(
                    conv_id=cid,
                    title=str(row.get("title") or cid[:8]).strip(),
                    workspace_name=_clean_workspace_name(str(row.get("workspace_uris") or "")),
                    run_state=run_state,
                    step_count=int(row.get("step_count") or 0),
                    last_modified_ms=_parse_timestamp_ms(row.get("last_modified_time")),
                    raw_summary=str(row.get("raw_summary") or ""),
                    is_current_commander=(cid == self.self_conv_id),
                )
            )

        items.sort(key=lambda x: (1 if x.run_state == "running" else 0, x.last_modified_ms), reverse=True)
        return items[: self.max_fleet]

    def read_latest_reply(self, conv_id: str) -> tuple[str, int]:
        tpath = self.app_data / "brain" / conv_id / ".system_generated" / "logs" / "transcript.jsonl"
        text, step = _read_jsonl_step_content(tpath)
        if text:
            return text, step
        # Fallback to raw_summary in DB
        row = self._read_summaries_db(30).get(conv_id)
        if row and row.get("raw_summary"):
            return str(row["raw_summary"]), int(row.get("step_count") or 0)
        return "", 0

    def _run_agentapi_sync(self, args: list[str]) -> tuple[bool, str]:
        exe = _find_agentapi()
        if not exe:
            return False, "未找到 agentapi，请在 Antigravity Sidecar 面板启动本服务"
        cmd = [exe, *args]
        try:
            proc = subprocess.run(
                cmd,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=20,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            out = (proc.stdout or proc.stderr or "").strip()
            if proc.returncode != 0 and "ANTIGRAVITY_LS_ADDRESS" in out:
                return False, "当前服务是手动启动的，没有接入 Antigravity 后台权限。请在 Antigravity 自动化面板启用贾维斯手表总管桥。"
            return proc.returncode == 0, out
        except Exception as exc:
            return False, str(exc)

    async def send_message(self, conv_id: str, prompt: str) -> tuple[bool, str]:
        safe_prompt = (prompt or "").strip()
        if not conv_id or not safe_prompt:
            return False, "会话ID或指令为空"
        return await asyncio.to_thread(self._run_agentapi_sync, ["send-message", conv_id, safe_prompt])

    async def new_conversation(self, prompt: str, title: str | None = None) -> tuple[bool, str]:
        safe_prompt = (prompt or "").strip()
        if not safe_prompt:
            return False, "新建任务内容为空"
        args = ["new-conversation"]
        if title:
            args.append(f"--title={title}")
        args.extend(["--", safe_prompt])
        return await asyncio.to_thread(self._run_agentapi_sync, args)
