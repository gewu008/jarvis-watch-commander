from __future__ import annotations

import asyncio
import hashlib
import importlib.util
import io
import logging
import os
import shutil
import tempfile
import wave
from datetime import datetime
from pathlib import Path
from typing import Any

from .config import BASE_DIR, CACHE_TTS_DIR

LOGGER = logging.getLogger("jarvis.watch.tts")

DEFAULT_HOURLY_QUOTES: dict[int, list[str]] = {
    0: ["先生，午夜十二点了。全系统切入静默巡检模式，祝您安眠。"],
    1: ["先生，凌晨一点了。夜深露重，请早些休息。"],
    2: ["先生，凌晨两点。夜风清朗，系统为您持续守夜。"],
    3: ["先生，凌晨三点。万物沉睡，全模块运行平稳。"],
    4: ["先生，凌晨四点。黎明前夕，算力引擎状态良好。"],
    5: ["先生，凌晨五点。天色将明，祝您今日高效顺畅。"],
    6: ["先生，早上六点整。晨光微露，准备迎接全新的一天。"],
    7: ["先生，早上七点整。清晨神清气爽，记得补充水分。"],
    8: ["先生，上午八点整。新的一天正式启航，随时听候差遣。"],
    9: ["先生，上午九点整。专注黄金时段开启，祝您进展顺利。"],
    10: ["先生，上午十点整。系统指标平稳，注意适时起身活动。"],
    11: ["先生，上午十一点整。临近正午，留意工作节奏与用眼休息。"],
    12: ["先生，正午十二点整。到了午餐与小憩时间，请适当放松。"],
    13: ["先生，下午一点整。午后时段开启，能量补给完毕。"],
    14: ["先生，下午两点整。状态在线，如有任务可直接吩咐。"],
    15: ["先生，下午三点整。饮茶片刻，保持专注高效。"],
    16: ["先生，下午四点整。今日进度过半，系统一切正常。"],
    17: ["先生，下午五点整。接近傍晚，祝您工作收尾顺遂。"],
    18: ["先生，傍晚六点整。暮色四合，记得按时用晚餐。"],
    19: ["先生，晚上七点整。华灯初上，工作与生活请张弛有度。"],
    20: ["先生，晚上八点整。夜间巡检持续在线，请安心安排。"],
    21: ["先生，晚上九点整。夜色已深，请注意舒缓身心。"],
    22: ["先生，晚上十点整。建议逐步收尾，准备进入休息模式。"],
    23: ["先生，晚上十一点整。夜深人静，注意早些歇息。"],
}


def _load_hourly_quotes() -> dict[int, list[str]]:
    custom_path = os.environ.get("JARVIS_HOURLY_QUOTES_FILE", "").strip()
    if custom_path and Path(custom_path).is_file():
        try:
            spec = importlib.util.spec_from_file_location("custom_jarvis_quotes", custom_path)
            if spec and spec.loader:
                import sys
                mod = importlib.util.module_from_spec(spec)
                sys.modules["custom_jarvis_quotes"] = mod
                spec.loader.exec_module(mod)
                quotes = getattr(mod, "HOURLY_QUOTES", None)
                if isinstance(quotes, dict) and len(quotes) >= 24:
                    return quotes
        except Exception as exc:
            LOGGER.warning("Could not load custom hourly quotes, using defaults: %s", exc)
    return DEFAULT_HOURLY_QUOTES


HOURLY_QUOTES = _load_hourly_quotes()


def pick_hourly_text(hour: int, day_of_year: int | None = None) -> str:
    h = int(hour) % 24
    pool = HOURLY_QUOTES.get(h) or DEFAULT_HOURLY_QUOTES[h]
    doy = day_of_year if day_of_year is not None else datetime.now().timetuple().tm_yday
    return str(pool[doy % len(pool)])


def format_time_cn(dt: datetime | None = None) -> str:
    now = dt or datetime.now()
    h = now.hour
    if h < 6:
        period = "凌晨"
    elif h < 12:
        period = "上午"
    elif h == 12:
        period = "正午"
    elif h < 18:
        period = "下午"
    else:
        period = "晚上"
    h12 = h if h <= 12 else h - 12
    if h == 0:
        h12 = 12
    if now.minute == 0:
        return f"{period}{h12}点整"
    return f"{period}{h12}点{now.minute}分"


class JarvisTtsEngine:
    """Neural J.A.R.V.I.S. TTS synthesizer producing both MP3 and 24kHz mono PCM WAV."""

    def __init__(self, cache_dir: Path, cfg: dict[str, Any]) -> None:
        self.cache_dir = Path(cache_dir)
        self.cache_dir.mkdir(parents=True, exist_ok=True)
        vcfg = cfg.get("voice") or {}
        self.voice_name = str(vcfg.get("voice_name") or "zh-CN-YunjianNeural")
        self.rate = str(vcfg.get("rate") or "-3%")
        self.pitch = str(vcfg.get("pitch") or "-4Hz")
        self.proxy = str(cfg.get("proxy") or "").strip() or None
        self._lock = asyncio.Lock()

    def _key(self, text: str) -> str:
        sig = f"{self.voice_name}|{self.rate}|{self.pitch}|{text}"
        return hashlib.sha256(sig.encode("utf-8")).hexdigest()[:16]

    async def synthesize_mp3(self, text: str, target_path: Path | None = None, prefix: str = "tts") -> Path:
        clean_text = (text or "").strip() or "先生，我在。"
        dest = Path(target_path) if target_path else (self.cache_dir / f"{prefix}_{self._key(clean_text)}.mp3")
        dest.parent.mkdir(parents=True, exist_ok=True)
        if dest.is_file() and dest.stat().st_size > 2048:
            return dest

        async with self._lock:
            if dest.is_file() and dest.stat().st_size > 2048:
                return dest
            import edge_tts

            proxy_candidates = [self.proxy, None] if self.proxy else [None]
            last_err: Exception | None = None
            for px in proxy_candidates:
                fd, tmp_name = tempfile.mkstemp(suffix=".mp3", dir=str(dest.parent))
                os.close(fd)
                tmp_path = Path(tmp_name)
                try:
                    kwargs: dict[str, Any] = {
                        "voice": self.voice_name,
                        "rate": self.rate,
                        "pitch": self.pitch,
                    }
                    if px:
                        kwargs["proxy"] = px
                    comm = edge_tts.Communicate(clean_text, **kwargs)
                    await asyncio.wait_for(comm.save(str(tmp_path)), timeout=28.0)
                    if tmp_path.stat().st_size > 2048:
                        tmp_path.replace(dest)
                        return dest
                except Exception as exc:
                    last_err = exc
                    LOGGER.warning("edge_tts attempt failed (proxy=%s): %s", px, exc)
                finally:
                    if tmp_path.exists():
                        tmp_path.unlink(missing_ok=True)
            raise RuntimeError(f"edge_tts failed for text len={len(clean_text)}: {last_err}")

    @staticmethod
    def mp3_to_wav_24k_sync(mp3_path: Path, wav_path: Path) -> Path:
        """Decode MP3 to 24kHz 16-bit mono PCM WAV in-process using PyAV."""
        import av

        pcm_buf = io.BytesIO()
        resampler = av.AudioResampler(format="s16", layout="mono", rate=24000)
        with av.open(str(mp3_path)) as container:
            stream = container.streams.audio[0]
            for frame in container.decode(stream):
                for out_frame in resampler.resample(frame):
                    pcm_buf.write(out_frame.to_ndarray().tobytes())
            for out_frame in resampler.resample(None):
                pcm_buf.write(out_frame.to_ndarray().tobytes())

        fd, tmp_name = tempfile.mkstemp(suffix=".wav", dir=str(wav_path.parent))
        os.close(fd)
        tmp_wav = Path(tmp_name)
        try:
            with wave.open(str(tmp_wav), "wb") as wf:
                wf.setnchannels(1)
                wf.setsampwidth(2)
                wf.setframerate(24000)
                wf.writeframes(pcm_buf.getvalue())
            tmp_wav.replace(wav_path)
            return wav_path
        finally:
            if tmp_wav.exists():
                tmp_wav.unlink(missing_ok=True)

    async def synthesize_wav(self, text: str, prefix: str = "reply") -> Path:
        clean_text = (text or "").strip() or "先生，请吩咐。"
        key = self._key(clean_text)
        wav_path = CACHE_TTS_DIR / f"{prefix}_{key}.wav"
        wav_path.parent.mkdir(parents=True, exist_ok=True)
        if wav_path.is_file() and wav_path.stat().st_size > 2048:
            return wav_path

        mp3_path = CACHE_TTS_DIR / f"{prefix}_{key}.mp3"
        await self.synthesize_mp3(clean_text, target_path=mp3_path, prefix=prefix)
        return await asyncio.to_thread(self.mp3_to_wav_24k_sync, mp3_path, wav_path)

    async def synthesize_hourly_mp3(self, hour: int, dest_path: Path) -> Path:
        text = pick_hourly_text(hour)
        return await self.synthesize_mp3(text, target_path=dest_path, prefix=f"chime_{hour:02d}")
