from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import os
import re
import secrets
import sys
import time
from datetime import datetime
from pathlib import Path
from typing import Any

from aiohttp import web

# Support running both as `python -m server.commander_server` and `python server/commander_server.py`
if __package__ is None or __package__ == "":
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from server.antigravity_hub import AntigravityHub, ConversationItem
from server.asr_engine import JarvisAsrEngine
from server.config import BASE_DIR, CACHE_TTS_DIR, VERTEX_SA_LOCAL_PATH, load_settings, setup_logging
from server.spoken_summarizer import _extract_target, _short_title, clean_for_speech, route_voice_command
from server.tts_engine import JarvisTtsEngine, format_time_cn, pick_hourly_text

LOGGER = setup_logging()


class WatchCommanderServer:
    def __init__(self) -> None:
        self.cfg, self.auth_token = load_settings()
        self.enable_local_audio = bool(self.cfg.get("enable_local_audio", False))
        self.alert_cooldown_sec = float(self.cfg.get("alert_cooldown_sec") or 90.0)
        self.tts = JarvisTtsEngine(CACHE_TTS_DIR, self.cfg)
        self.asr = JarvisAsrEngine(self.cfg)
        self.hub = AntigravityHub(max_fleet=int(self.cfg.get("max_fleet") or 12))
        self.session = None
        self.ws_clients: set[web.WebSocketResponse] = set()
        self.fleet: list[ConversationItem] = []
        self._last_states: dict[str, tuple[str, int]] = {}
        self._last_alert_at: dict[str, float] = {}
        self._watcher_primed = False
        self._tasks: list[asyncio.Task[Any]] = []
        self._latest_focused_id = ""
        self._latest_pending_alert_id = ""
        self._pending_idle_polls: dict[str, int] = {}
        self._apk_sha_cache: tuple[int, int, str] | None = None
        self.vertex_sa_path = VERTEX_SA_LOCAL_PATH

    async def _maybe_tts_url(self, speech: str, prefix: str) -> str:
        if not self.enable_local_audio:
            return ""
        wav_path = await self.tts.synthesize_wav(speech, prefix=prefix)
        return f"/api/audio/{wav_path.name}"

    def _authorized(self, request: web.Request) -> bool:
        auth = request.headers.get("Authorization", "")
        token = ""
        if auth.lower().startswith("bearer "):
            token = auth[7:].strip()
        return bool(token) and secrets.compare_digest(token, self.auth_token)

    def _fleet_payload(self) -> dict[str, Any]:
        running = sum(1 for x in self.fleet if x.run_state == "running")
        return {
            "ts": int(datetime.now().timestamp() * 1000),
            "running_count": running,
            "total_count": len(self.fleet),
            "asr_device": self.asr.device_used if self.enable_local_audio else "disabled",
            "conversations": [it.to_dict(i + 1) for i, it in enumerate(self.fleet)],
        }

    async def broadcast(self, payload: dict[str, Any]) -> None:
        if not self.ws_clients:
            return
        raw = json.dumps(payload, ensure_ascii=False)
        live = [ws for ws in list(self.ws_clients) if not ws.closed]
        for ws in list(self.ws_clients):
            if ws.closed:
                self.ws_clients.discard(ws)
        if not live:
            return
        results = await asyncio.gather(
            *(asyncio.wait_for(ws.send_str(raw), timeout=3.0) for ws in live),
            return_exceptions=True,
        )
        for ws, res in zip(live, results):
            if isinstance(res, Exception):
                self.ws_clients.discard(ws)

    async def _watcher_loop(self) -> None:
        """Monitor all Antigravity windows and broadcast proactive completion alerts."""
        poll_sec = float(self.cfg.get("poll_interval_sec") or 2.5)
        while True:
            try:
                assert self.session is not None
                items = await self.hub.list_fleet(self.session)
                old_sig = [(x.conv_id, x.run_state, x.step_count) for x in self.fleet]
                new_sig = [(x.conv_id, x.run_state, x.step_count) for x in items]
                self.fleet = items

                if not self._watcher_primed:
                    for it in items:
                        self._last_states[it.conv_id] = (it.run_state, it.step_count)
                    self._watcher_primed = True
                else:
                    for it in items:
                        if it.is_current_commander:
                            self._last_states[it.conv_id] = (it.run_state, it.step_count)
                            continue
                        prev_state, prev_steps = self._last_states.get(it.conv_id, (it.run_state, it.step_count))
                        self._last_states[it.conv_id] = (it.run_state, it.step_count)

                        # Trigger proactive alert only after remaining IDLE for 2 consecutive polls
                        if prev_state == "running" and it.run_state == "idle":
                            self._pending_idle_polls[it.conv_id] = 1
                        elif it.run_state == "idle" and self._pending_idle_polls.get(it.conv_id, 0) > 0:
                            cnt = self._pending_idle_polls[it.conv_id] + 1
                            if cnt >= 2:
                                self._pending_idle_polls.pop(it.conv_id, None)
                                now_mono = time.monotonic()
                                last_at = self._last_alert_at.get(it.conv_id, 0.0)
                                if (now_mono - last_at) < self.alert_cooldown_sec:
                                    continue
                                self._last_alert_at[it.conv_id] = now_mono
                                short_title = it.title[:18] or it.conv_id[:8]
                                prompt_text = f"先生，『{short_title}』已经干完活了，轻触表盘即可听取汇报。"
                                LOGGER.info("Detected task completion on conv=%s title=%s", it.conv_id[:8], short_title)
                                audio_url = await self._maybe_tts_url(prompt_text, prefix="alert")
                                self._latest_pending_alert_id = it.conv_id
                                self._latest_focused_id = it.conv_id
                                await self.broadcast({
                                    "type": "task_completed",
                                    "conv_id": it.conv_id,
                                    "title": short_title,
                                    "prompt_text": prompt_text,
                                    "audio_url": audio_url,
                                })
                        else:
                            self._pending_idle_polls.pop(it.conv_id, None)

                if old_sig != new_sig:
                    await self.broadcast({"type": "fleet_update", "data": self._fleet_payload()})
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                LOGGER.warning("Watcher loop error: %s", exc)
            await asyncio.sleep(poll_sec)

    async def handle_health(self, request: web.Request) -> web.Response:
        return web.json_response({
            "ok": True,
            "service": "jarvis-watch-commander",
            "pid": os.getpid(),
            "antigravity_connected": bool(self.hub.ls_address),
            "enable_local_audio": self.enable_local_audio,
            "asr_device": self.asr.device_used if self.enable_local_audio else "disabled",
            "ws_clients": len(self.ws_clients),
        })

    async def handle_fleet(self, request: web.Request) -> web.Response:
        if not self._authorized(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        assert self.session is not None
        self.fleet = await self.hub.list_fleet(self.session)
        return web.json_response(self._fleet_payload())

    async def handle_provision_vertex(self, request: web.Request) -> web.Response:
        if not self._authorized(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        if not self.vertex_sa_path.is_file():
            return web.json_response({"configured": False})
        try:
            raw_text = self.vertex_sa_path.read_text(encoding="utf-8-sig")
            parsed = json.loads(raw_text)
        except Exception:
            LOGGER.warning("Vertex SA local file could not be parsed as JSON.")
            return web.json_response({"configured": False, "error": "invalid_sa_json"}, status=400)

        if not isinstance(parsed, dict):
            LOGGER.warning("Vertex SA local file root must be a JSON object.")
            return web.json_response({"configured": False, "error": "invalid_sa_json"}, status=400)

        project_id = str(parsed.get("project_id") or "").strip()
        client_email = str(parsed.get("client_email") or "").strip()
        private_key = str(parsed.get("private_key") or "").strip()
        if not project_id or not client_email or not private_key:
            LOGGER.warning("Vertex SA local file missing required fields.")
            return web.json_response({"configured": False, "error": "invalid_sa_json"}, status=400)

        vcfg = load_settings()[0].get("vertex") or {}
        location = str(vcfg.get("location") or "global").strip() or "global"
        fallback_location = str(vcfg.get("fallback_location") or "us-central1").strip() or "us-central1"
        model = str(vcfg.get("model") or "gemini-3-flash-preview").strip() or "gemini-3-flash-preview"
        tts_voice = str(vcfg.get("tts_voice") or "cmn-CN-Wavenet-B").strip() or "cmn-CN-Wavenet-B"

        LOGGER.info("Provisioned Vertex SA config for project=%s location=%s", project_id, location)
        return web.json_response({
            "configured": True,
            "project_id": project_id,
            "sa_json": raw_text,
            "location": location,
            "fallback_location": fallback_location,
            "model": model,
            "tts_voice": tts_voice,
        })

    def _apk_file_and_version(self) -> tuple[Path, int, str]:
        apk_path = BASE_DIR / "releases" / "JarvisWatch-selfuse.apk"
        gradle_path = BASE_DIR / "watch-app" / "app" / "build.gradle.kts"
        ver_code = 0
        ver_name = ""
        if gradle_path.is_file():
            try:
                gtxt = gradle_path.read_text(encoding="utf-8", errors="replace")
                mc = re.search(r"versionCode\s*=\s*(\d+)", gtxt)
                mn = re.search(r'versionName\s*=\s*"([^"]+)"', gtxt)
                if mc:
                    ver_code = int(mc.group(1))
                if mn:
                    ver_name = mn.group(1).strip()
            except Exception:
                pass
        return apk_path, ver_code, ver_name

    async def handle_apk_info(self, request: web.Request) -> web.Response:
        if not self._authorized(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        apk_path, ver_code, ver_name = self._apk_file_and_version()
        if not apk_path.is_file():
            return web.json_response({"available": False})
        st = apk_path.stat()
        cache = self._apk_sha_cache
        if cache is not None and cache[0] == st.st_mtime_ns and cache[1] == st.st_size:
            digest = cache[2]
        else:
            def _sha256() -> str:
                h = hashlib.sha256()
                with apk_path.open("rb") as f:
                    for chunk in iter(lambda: f.read(1024 * 256), b""):
                        h.update(chunk)
                return h.hexdigest()

            digest = await asyncio.to_thread(_sha256)
            self._apk_sha_cache = (st.st_mtime_ns, st.st_size, digest)
        return web.json_response({
            "available": True,
            "filename": apk_path.name,
            "size_bytes": int(st.st_size),
            "sha256": digest,
            "version_code": ver_code,
            "version_name": ver_name,
            "mtime_ms": int(st.st_mtime * 1000),
        })

    async def handle_apk_latest(self, request: web.Request) -> web.Response:
        if not self._authorized(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        apk_path, _, _ = self._apk_file_and_version()
        if not apk_path.is_file():
            return web.json_response({"error": "apk not found"}, status=404)
        return web.FileResponse(
            apk_path,
            headers={
                "Content-Type": "application/vnd.android.package-archive",
                "Content-Disposition": f'attachment; filename="{apk_path.name}"',
            },
        )

    async def handle_audio(self, request: web.Request) -> web.Response:
        if not self._authorized(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        name = Path(request.match_info["filename"]).name
        path = (CACHE_TTS_DIR / name).resolve()
        if not path.is_file() or path.parent != CACHE_TTS_DIR.resolve():
            return web.Response(status=404, text="audio not found")
        ctype = "audio/wav" if path.suffix.lower() == ".wav" else "audio/mpeg"
        return web.FileResponse(path, headers={"Content-Type": ctype})

    async def handle_voice(self, request: web.Request) -> web.Response:
        if not self._authorized(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        if not self.enable_local_audio:
            return web.json_response({"error": "local_audio_disabled"}, status=503)
        wav_bytes = await request.read()
        focus_id = request.headers.get("X-Focus-Conv-Id", "").strip() or self._latest_focused_id
        pending_id = request.headers.get("X-Pending-Alert-Id", "").strip() or self._latest_pending_alert_id
        expect_next = request.headers.get("X-Expect-Next-Step", "0").strip() == "1"

        transcript, asr_sec = await asyncio.to_thread(self.asr.transcribe_wav_bytes, wav_bytes)
        LOGGER.info("ASR (%.2fs, dev=%s): %s", asr_sec, self.asr.device_used, transcript)

        assert self.session is not None
        self.fleet = await self.hub.list_fleet(self.session)
        result = await route_voice_command(
            text=transcript,
            fleet=self.fleet,
            focused_id=focus_id,
            pending_alert_id=pending_id,
            expect_next_step=expect_next,
            hub=self.hub,
        )
        if result.get("clear_pending"):
            self._latest_pending_alert_id = ""
        if result.get("focus_conv_id"):
            self._latest_focused_id = str(result["focus_conv_id"])

        wav_path = await self.tts.synthesize_wav(result["speech"], prefix="reply")
        return web.json_response({
            "transcript": transcript,
            "asr_sec": round(asr_sec, 3),
            "intent": result["intent"],
            "speech": result["speech"],
            "audio_url": f"/api/audio/{wav_path.name}",
            "focus_conv_id": result.get("focus_conv_id", ""),
            "focus_title": result.get("focus_title", ""),
            "auto_listen": bool(result.get("auto_listen", False)),
            "fleet": self._fleet_payload(),
        })

    async def handle_action(self, request: web.Request) -> web.Response:
        if not self._authorized(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        try:
            body = await request.json()
        except Exception:
            return web.json_response({"error": "invalid_json"}, status=400)
        if not isinstance(body, dict):
            return web.json_response({"error": "json_object_required"}, status=400)
        action = str(body.get("action") or "").strip().lower()
        conv_id = str(body.get("conv_id") or self._latest_focused_id).strip()
        detailed = bool(body.get("detailed", False))

        assert self.session is not None
        self.fleet = await self.hub.list_fleet(self.session)

        if action == "report_text":
            target_hint = str(body.get("target_hint") or body.get("text") or "").strip()
            item = _extract_target(target_hint, self.fleet, conv_id) if target_hint else None
            if item is None and conv_id:
                item = next((x for x in self.fleet if x.conv_id == conv_id), None)
            if item is None and self.fleet:
                item = self.fleet[0]
            if not item:
                return web.json_response({
                    "ok": False,
                    "conv_id": "",
                    "title": "",
                    "workspace": "",
                    "run_state": "idle",
                    "step_count": 0,
                    "raw_text": "",
                    "summary_text": "先生，目前没有可播报的会话记录。",
                })
            raw_reply, step_idx = await asyncio.to_thread(self.hub.read_latest_reply, item.conv_id)
            self._latest_focused_id = item.conv_id
            self._latest_pending_alert_id = ""
            return web.json_response({
                "ok": True,
                "conv_id": item.conv_id,
                "title": _short_title(item),
                "workspace": item.workspace_name,
                "run_state": item.run_state,
                "step_count": step_idx or item.step_count,
                "raw_text": raw_reply[:3500],
                "summary_text": clean_for_speech(raw_reply, detailed=True),
            })

        if action == "report":
            item = next((x for x in self.fleet if x.conv_id == conv_id), None) or (self.fleet[0] if self.fleet else None)
            if not item:
                speech = "先生，目前没有可播报的会话记录。"
                focus_id = ""
                focus_title = ""
            else:
                raw_reply, _ = await asyncio.to_thread(self.hub.read_latest_reply, item.conv_id)
                summary = clean_for_speech(raw_reply, detailed=detailed)
                speech = f"为您播报『{item.title[:18]}』的最新进度：{summary}。要让他继续做什么，直接吩咐就行。"
                focus_id = item.conv_id
                focus_title = item.title[:18]
                self._latest_focused_id = focus_id
                self._latest_pending_alert_id = ""
            audio_url = await self._maybe_tts_url(speech, prefix="report")
            return web.json_response({
                "intent": "report",
                "speech": speech,
                "audio_url": audio_url,
                "focus_conv_id": focus_id,
                "focus_title": focus_title,
                "auto_listen": bool(focus_id),
            })

        if action == "dismiss":
            self._latest_pending_alert_id = ""
            return web.json_response({"ok": True})

        if action == "chime":
            now = datetime.now()
            speech = f"先生，现在是{format_time_cn(now)}。{pick_hourly_text(now.hour)}"
            audio_url = await self._maybe_tts_url(speech, prefix="chime_now")
            return web.json_response({
                "intent": "time",
                "speech": speech,
                "audio_url": audio_url,
                "auto_listen": False,
            })

        if action == "send":
            prompt = str(body.get("text") or "").strip()
            target_hint = str(body.get("target_hint") or "").strip()
            explicit_cid = str(body.get("conv_id") or "").strip()
            target = _extract_target(target_hint, self.fleet, conv_id) if target_hint else None
            if target is None and explicit_cid:
                target = next((x for x in self.fleet if x.conv_id == explicit_cid), None)
            if target is None:
                target = next((x for x in self.fleet if x.conv_id == conv_id), None) or (self.fleet[0] if self.fleet else None)

            if not prompt:
                return web.json_response({"ok": False, "speech": "指令内容不能为空。", "audio_url": ""})
            if not target:
                return web.json_response({"ok": False, "speech": "没有找到可用的 Antigravity 窗口。", "audio_url": ""})

            ok, detail = await self.hub.send_message(target.conv_id, prompt)
            if ok:
                self._latest_focused_id = target.conv_id
            target_title = _short_title(target)
            speech = f"收到，先生。指令已送达『{target_title}』并继续执行。" if ok else f"发送失败：{clean_for_speech(detail)}"
            audio_url = await self._maybe_tts_url(speech, prefix="send")
            return web.json_response({
                "ok": ok,
                "speech": speech,
                "audio_url": audio_url,
                "focus_conv_id": target.conv_id,
                "focus_title": target_title,
                "auto_listen": False,
            })

        if action == "new_conv":
            prompt = str(body.get("text") or body.get("prompt") or "").strip()
            if not prompt:
                return web.json_response({"ok": False, "speech": "新窗口任务内容不能为空。", "audio_url": ""})
            ok, detail = await self.hub.new_conversation(prompt)
            speech = "收到，先生。已为您开启新的 Antigravity 会话并开始执行。" if ok else f"新开窗口失败：{clean_for_speech(detail)}"
            audio_url = await self._maybe_tts_url(speech, prefix="new_conv")
            return web.json_response({
                "ok": ok,
                "detail": detail,
                "speech": speech,
                "audio_url": audio_url,
                "auto_listen": False,
            })

        if action == "sync_memos":
            raw_memos = body.get("memos") or []
            target_hint = str(body.get("target_hint") or body.get("text") or "").strip()
            clean_memos: list[dict[str, str]] = []
            if isinstance(raw_memos, list):
                for m in raw_memos:
                    if isinstance(m, dict):
                        content = str(m.get("content") or "").strip()
                        if content:
                            clean_memos.append({
                                "id": str(m.get("id") or "").strip(),
                                "content": content,
                                "created_at": str(m.get("created_at") or "").strip(),
                            })
                    elif isinstance(m, str) and m.strip():
                        clean_memos.append({"id": "", "content": m.strip(), "created_at": ""})

            if not clean_memos:
                speech = "先生，手表本地目前没有待同步的新备忘录。"
                audio_url = await self._maybe_tts_url(speech, prefix="memos_empty")
                return web.json_response({
                    "ok": True,
                    "synced_count": 0,
                    "intent": "sync_memos",
                    "speech": speech,
                    "audio_url": audio_url,
                    "auto_listen": False,
                })

            lines = [f"[来自 J.A.R.V.I.S. Watch 手表本地备忘录（用户语音显式同步，共 {len(clean_memos)} 条）]"]
            for idx, m in enumerate(clean_memos, 1):
                ts = f" ({m['created_at']})" if m["created_at"] else ""
                lines.append(f"{idx}.{ts} {m['content']}")
            formatted_msg = "\n".join(lines)

            target_title = ""
            target_cid = conv_id
            if any(k in target_hint for k in ("新开", "新建", "新窗口", "新会话")):
                ok, detail = await self.hub.new_conversation(formatted_msg)
                target_title = "新建会话窗口"
            else:
                target = _extract_target(target_hint, self.fleet, conv_id)
                if target is None:
                    ok, detail = False, "没有找到可用的 Antigravity 窗口"
                else:
                    target_cid = target.conv_id
                    target_title = _short_title(target)
                    ok, detail = await self.hub.send_message(target_cid, formatted_msg)
                    if ok:
                        self._latest_focused_id = target_cid

            if ok:
                speech = f"先生，已将手表的{len(clean_memos)}条本地备忘录同步发送给『{target_title}』窗口。"
                synced_count = len(clean_memos)
            else:
                speech = f"抱歉先生，同步手表备忘录失败：{clean_for_speech(detail)}"
                synced_count = 0

            audio_url = await self._maybe_tts_url(speech, prefix="sync_memos")
            return web.json_response({
                "ok": ok,
                "synced_count": synced_count,
                "intent": "sync_memos",
                "speech": speech,
                "audio_url": audio_url,
                "focus_conv_id": target_cid,
                "focus_title": target_title,
                "auto_listen": False,
            })

        return web.json_response({"error": "unknown action"}, status=400)

    async def handle_ws(self, request: web.Request) -> web.WebSocketResponse:
        if not self._authorized(request):
            raise web.HTTPUnauthorized(text="unauthorized")
        ws = web.WebSocketResponse(heartbeat=60.0)
        await ws.prepare(request)
        self.ws_clients.add(ws)
        LOGGER.info("Watch WebSocket connected (total=%d)", len(self.ws_clients))
        try:
            await ws.send_json({"type": "fleet_update", "data": self._fleet_payload()})
            async for msg in ws:
                if msg.type == web.WSMsgType.TEXT and msg.data.strip() == "ping":
                    await ws.send_str("pong")
        finally:
            self.ws_clients.discard(ws)
            LOGGER.info("Watch WebSocket disconnected (total=%d)", len(self.ws_clients))
        return ws

    async def on_startup(self, app: web.Application) -> None:
        import aiohttp

        self.session = aiohttp.ClientSession()
        if self.enable_local_audio:
            asyncio.create_task(asyncio.to_thread(self.asr.ensure_loaded))
        self._tasks.append(asyncio.create_task(self._watcher_loop()))

    async def on_cleanup(self, app: web.Application) -> None:
        for t in self._tasks:
            t.cancel()
        if self.session is not None:
            await self.session.close()


def create_app() -> web.Application:
    srv = WatchCommanderServer()
    app = web.Application(client_max_size=16 * 1024 * 1024)
    app["commander"] = srv
    app.on_startup.append(srv.on_startup)
    app.on_cleanup.append(srv.on_cleanup)
    app.router.add_get("/health", srv.handle_health)
    app.router.add_get("/api/fleet", srv.handle_fleet)
    app.router.add_get("/api/provision/vertex", srv.handle_provision_vertex)
    app.router.add_get("/api/apk/info", srv.handle_apk_info)
    app.router.add_get("/api/apk/latest", srv.handle_apk_latest)
    app.router.add_post("/api/voice", srv.handle_voice)
    app.router.add_post("/api/action", srv.handle_action)
    app.router.add_get("/api/audio/{filename}", srv.handle_audio)
    app.router.add_get("/ws", srv.handle_ws)
    return app


def main() -> None:
    cfg, _ = load_settings()
    host = str(cfg.get("host") or "0.0.0.0")
    port = int(cfg.get("port") or 8792)
    LOGGER.info("Starting J.A.R.V.I.S. Watch Commander on %s:%d (dir=%s)", host, port, BASE_DIR)
    web.run_app(create_app(), host=host, port=port, print=None)


if __name__ == "__main__":
    main()
