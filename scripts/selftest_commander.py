from __future__ import annotations

import asyncio
import json
import sys
from pathlib import Path

import aiohttp

BASE_DIR = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE_DIR))

from server.config import CACHE_TTS_DIR, load_settings
from server.tts_engine import JarvisTtsEngine


async def run_tests(port: int = 8792) -> None:
    _, token = load_settings()
    base = f"http://127.0.0.1:{port}"
    headers = {"Authorization": f"Bearer {token}"}

    async with aiohttp.ClientSession() as sess:
        # 1. Public health
        async with sess.get(f"{base}/health") as r:
            assert r.status == 200, f"/health -> {r.status}"
            h = await r.json()
            print("1. /health OK:", h)

        # 2. Unauthorized check
        async with sess.get(f"{base}/api/fleet") as r:
            assert r.status == 401, f"Expected 401 without token, got {r.status}"
            print("2. /api/fleet auth guard OK (401)")

        # 3. Fleet check
        async with sess.get(f"{base}/api/fleet", headers=headers) as r:
            assert r.status == 200, f"/api/fleet -> {r.status}"
            fl = await r.json()
            convs = fl.get("conversations") or []
            print(f"3. /api/fleet OK: total={fl.get('total_count')}, running={fl.get('running_count')}")
            assert len(convs) >= 1, "No Antigravity conversations returned"

        # 4. Synthesize real spoken Mandarin query WAV & test full ASR -> Router -> TTS WAV pipeline
        tts = JarvisTtsEngine(CACHE_TTS_DIR, load_settings()[0])
        q_wav = await tts.synthesize_wav("现在都有谁在干活", prefix="selftest_q")
        wav_bytes = q_wav.read_bytes()
        assert wav_bytes[:4] == b"RIFF", "Synthesized question not valid RIFF WAV"

        async with sess.post(f"{base}/api/voice", data=wav_bytes, headers=headers) as r:
            assert r.status == 200, f"/api/voice -> {r.status}: {await r.text()}"
            vres = await r.json()
            print("4. /api/voice OK:", json.dumps({
                "transcript": vres.get("transcript"),
                "asr_sec": vres.get("asr_sec"),
                "intent": vres.get("intent"),
                "speech_preview": (vres.get("speech") or "")[:70],
                "auto_listen": vres.get("auto_listen"),
            }, ensure_ascii=False))
            assert vres.get("audio_url"), "Missing audio_url"

        # 5. Fetch synthesized TTS WAV reply
        async with sess.get(f"{base}{vres['audio_url']}", headers=headers) as r:
            assert r.status == 200, f"GET audio -> {r.status}"
            rep_bytes = await r.read()
            assert rep_bytes[:4] == b"RIFF" and len(rep_bytes) > 8000, f"Invalid reply WAV size={len(rep_bytes)}"
            print(f"5. /api/audio OK: {len(rep_bytes)} bytes RIFF WAV")

        # 6. Test /api/action report on newest conversation
        target_cid = convs[0]["conv_id"]
        async with sess.post(
            f"{base}/api/action",
            json={"action": "report", "conv_id": target_cid},
            headers=headers,
        ) as r:
            assert r.status == 200, f"/api/action report -> {r.status}"
            rres = await r.json()
            sp = rres.get("speech") or ""
            assert "```" not in sp and "file://" not in sp, f"Raw markdown leaked: {sp}"
            print(f"6. /api/action(report) OK: {sp[:80]}...")

    print("ALL COMMANDER SELFTESTS PASSED.")


if __name__ == "__main__":
    asyncio.run(run_tests())
