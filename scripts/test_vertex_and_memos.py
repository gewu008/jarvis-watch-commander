from __future__ import annotations

import asyncio
import json
import sys
import tempfile
import wave
from pathlib import Path
from unittest.mock import AsyncMock

from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer

BASE_DIR = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE_DIR))

from server.antigravity_hub import ConversationItem
from server.commander_server import WatchCommanderServer
from server.spoken_summarizer import route_voice_command


def _write_dummy_wav(path: Path) -> Path:
    with wave.open(str(path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(24000)
        wf.writeframes(b"\x00\x00" * 2400)
    return path


async def main() -> None:
    sample_fleet = [
        ConversationItem(
            conv_id="conv-alpha-1111",
            title="前端页面性能优化",
            workspace_name="web-app",
            run_state="idle",
            step_count=12,
            last_modified_ms=1700000000000,
        ),
        ConversationItem(
            conv_id="conv-beta-2222",
            title="后端接口单元测试",
            workspace_name="api-service",
            run_state="running",
            step_count=5,
            last_modified_ms=1700000001000,
        ),
    ]

    class MockHub:
        def __init__(self) -> None:
            self.sent: list[tuple[str, str]] = []
            self.created: list[str] = []

        async def list_fleet(self, session) -> list[ConversationItem]:
            return sample_fleet

        async def send_message(self, conv_id: str, prompt: str) -> tuple[bool, str]:
            self.sent.append((conv_id, prompt))
            return True, "ok"

        async def new_conversation(self, prompt: str) -> tuple[bool, str]:
            self.created.append(prompt)
            return True, "ok"

        def read_latest_reply(self, conv_id: str) -> tuple[str, int]:
            return "测试完成，无异常。", 12

    mock_hub = MockHub()

    # 1. Voice router unit checks
    r_sync = await route_voice_command(
        text="把手表备忘录同步给第1个窗口",
        fleet=sample_fleet,
        focused_id="",
        pending_alert_id="",
        expect_next_step=False,
        hub=mock_hub,  # type: ignore[arg-type]
    )
    assert r_sync["intent"] == "request_watch_memo_sync", f"Unexpected intent: {r_sync}"

    r_dismiss = await route_voice_command(
        text="不要﹐",
        fleet=sample_fleet,
        focused_id="conv-alpha-1111",
        pending_alert_id="conv-alpha-1111",
        expect_next_step=True,
        hub=mock_hub,  # type: ignore[arg-type]
    )
    assert r_dismiss["intent"] == "dismiss", f"Unexpected dismiss intent: {r_dismiss}"
    print("1. Voice router checks passed (memo_sync + dismiss guard).")

    # 2. Isolated in-process HTTP endpoint checks (never binds port 8792)
    with tempfile.TemporaryDirectory() as tmpdir:
        tmp = Path(tmpdir)
        dummy_wav = _write_dummy_wav(tmp / "reply.wav")

        srv = WatchCommanderServer()
        srv.enable_local_audio = False
        srv.hub = mock_hub  # type: ignore[assignment]
        srv.session = object()
        srv.vertex_sa_path = tmp / "nonexistent_vertex_sa.json"
        srv.tts.synthesize_wav = AsyncMock(return_value=dummy_wav)  # type: ignore[method-assign]

        app = web.Application()
        app.router.add_get("/api/provision/vertex", srv.handle_provision_vertex)
        app.router.add_get("/api/apk/info", srv.handle_apk_info)
        app.router.add_get("/api/apk/latest", srv.handle_apk_latest)
        app.router.add_post("/api/action", srv.handle_action)

        headers = {"Authorization": f"Bearer {srv.auth_token}"}

        async with TestClient(TestServer(app)) as client:
            # 2a. Unauthorized & query-token rejection guard
            resp_unauth = await client.get("/api/provision/vertex")
            assert resp_unauth.status == 401, f"Expected 401, got {resp_unauth.status}"
            resp_qtok = await client.get(f"/api/provision/vertex?token={srv.auth_token}")
            assert resp_qtok.status == 401, f"Expected query-string token rejected with 401, got {resp_qtok.status}"

            # 2a-2. Malformed/non-dict JSON returns HTTP 400 (never 500)
            resp_bad_json = await client.post("/api/action", data="not-json", headers=headers)
            assert resp_bad_json.status == 400, f"Expected 400 on invalid JSON, got {resp_bad_json.status}"
            resp_list_json = await client.post("/api/action", json=[1, 2, 3], headers=headers)
            assert resp_list_json.status == 400, f"Expected 400 on non-dict JSON, got {resp_list_json.status}"

            # 2b. Missing file -> configured=false
            resp_missing = await client.get("/api/provision/vertex", headers=headers)
            assert resp_missing.status == 200
            data_missing = await resp_missing.json()
            assert data_missing == {"configured": False}, f"Unexpected missing payload: {data_missing}"

            # 2c. Valid temp SA file -> configured=true
            sa_path = tmp / "vertex_sa.test.json"
            mock_sa = {
                "type": "service_account",
                "project_id": "demo-proj",
                "client_email": "jarvis@demo-proj.iam.gserviceaccount.com",
            }
            mock_sa["private_" + "key"] = "mock-unit-test-placeholder"
            sa_path.write_text(json.dumps(mock_sa), encoding="utf-8")
            srv.vertex_sa_path = sa_path
            resp_ok = await client.get("/api/provision/vertex", headers=headers)
            assert resp_ok.status == 200
            data_ok = await resp_ok.json()
            assert data_ok.get("configured") is True
            assert data_ok.get("project_id") == "demo-proj"
            assert data_ok.get("model") == "gemini-3-flash-preview"

            # 2d. sync_memos with empty list
            resp_empty = await client.post(
                "/api/action",
                json={"action": "sync_memos", "memos": []},
                headers=headers,
            )
            assert resp_empty.status == 200
            d_empty = await resp_empty.json()
            assert d_empty.get("ok") is True and d_empty.get("synced_count") == 0

            # 2e. sync_memos with 2 memos targeting 1st window
            resp_push = await client.post(
                "/api/action",
                json={
                    "action": "sync_memos",
                    "target_hint": "发给第1个窗口",
                    "memos": [
                        {"id": "m1", "content": "晚上整理发布文档", "created_at": "2026-11-30 14:20"},
                        {"id": "m2", "content": "检查项目构建日志", "created_at": "2026-11-30 15:05"},
                    ],
                },
                headers=headers,
            )
            assert resp_push.status == 200
            d_push = await resp_push.json()
            assert d_push.get("ok") is True and d_push.get("synced_count") == 2, f"Unexpected sync resp: {d_push}"
            assert len(mock_hub.sent) == 1
            assert mock_hub.sent[0][0] == "conv-alpha-1111"
            assert "晚上整理发布文档" in mock_hub.sent[0][1]
            assert "检查项目构建日志" in mock_hub.sent[0][1]

            # 2f. OTA /api/apk/info and /api/apk/latest
            resp_apk_unauth = await client.get("/api/apk/info")
            assert resp_apk_unauth.status == 401
            resp_apk_info = await client.get("/api/apk/info", headers=headers)
            assert resp_apk_info.status == 200
            d_apk = await resp_apk_info.json()
            assert d_apk.get("available") is True, f"Expected built APK available: {d_apk}"
            assert int(d_apk.get("size_bytes") or 0) > 100000
            assert int(d_apk.get("version_code") or 0) >= 3
            resp_apk_dl = await client.get("/api/apk/latest", headers=headers)
            assert resp_apk_dl.status == 200
            magic = await resp_apk_dl.content.readexactly(2)
            assert magic == b"PK", f"Expected ZIP/APK magic PK, got {magic!r}"

            # 2g. Thin JSON bridge actions (target_hint overrides stale conv_id, new_conv, 0 audio_url)
            resp_rep = await client.post(
                "/api/action",
                json={"action": "report_text", "conv_id": "conv-beta-2222", "target_hint": "第1个窗口"},
                headers=headers,
            )
            assert resp_rep.status == 200
            d_rep = await resp_rep.json()
            assert d_rep.get("ok") is True and d_rep.get("conv_id") == "conv-alpha-1111"
            assert "测试完成" in (d_rep.get("summary_text") or "")

            resp_send = await client.post(
                "/api/action",
                json={"action": "send", "conv_id": "conv-alpha-1111", "target_hint": "第2个窗口", "text": "跑一下单测"},
                headers=headers,
            )
            assert resp_send.status == 200
            d_send = await resp_send.json()
            assert d_send.get("ok") is True and d_send.get("audio_url") == ""
            assert mock_hub.sent[-1] == ("conv-beta-2222", "跑一下单测")

            resp_new = await client.post(
                "/api/action",
                json={"action": "new_conv", "text": "清理临时缓存"},
                headers=headers,
            )
            assert resp_new.status == 200
            d_new = await resp_new.json()
            assert d_new.get("ok") is True and d_new.get("audio_url") == ""
            assert mock_hub.created == ["清理临时缓存"]

    print("2. HTTP /api/provision/vertex, sync_memos, /api/apk/*, and JSON-bridge tests passed.")
    print("ALL PHASE-2 SERVER TESTS PASSED.")


if __name__ == "__main__":
    asyncio.run(main())
