from __future__ import annotations

import io
import logging
import os
import sys
import threading
import time
import wave
from pathlib import Path
from typing import Any

import numpy as np

from .config import CACHE_MODELS_DIR

LOGGER = logging.getLogger("jarvis.watch.asr")
_DLL_HANDLES: list[Any] = []


def _register_nvidia_dll_dirs() -> None:
    """Register pip-installed nvidia-cublas/cudnn bin directories so CTranslate2 finds CUDA 12 DLLs."""
    roots = [
        Path(sys.prefix) / "Lib" / "site-packages" / "nvidia",
        Path(__file__).resolve().parent.parent / ".venv" / "Lib" / "site-packages" / "nvidia",
    ]
    for root in roots:
        if not root.is_dir():
            continue
        for bin_dir in root.glob("*/bin"):
            if bin_dir.is_dir():
                bstr = str(bin_dir)
                if bstr not in os.environ.get("PATH", ""):
                    os.environ["PATH"] = bstr + os.pathsep + os.environ.get("PATH", "")
                add_fn = getattr(os, "add_dll_directory", None)
                if add_fn is not None:
                    try:
                        _DLL_HANDLES.append(add_fn(bstr))
                    except OSError:
                        pass


def _decode_wav_to_16k_float32(wav_bytes: bytes) -> np.ndarray:
    """Decode PCM WAV bytes cleanly in-memory to 16kHz mono float32 ndarray (avoids av.open metadata_errors bug)."""
    with wave.open(io.BytesIO(wav_bytes), "rb") as wf:
        ch = wf.getnchannels()
        sw = wf.getsampwidth()
        sr = wf.getframerate()
        raw = wf.readframes(wf.getnframes())

    if sw != 2:
        raise ValueError(f"Unsupported WAV sample width: {sw}")
    samples = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
    if ch > 1:
        samples = samples.reshape(-1, ch).mean(axis=1)
    if sr != 16000 and len(samples) > 1:
        new_len = int(round(len(samples) * (16000.0 / sr)))
        x_old = np.linspace(0.0, 1.0, len(samples), endpoint=False)
        x_new = np.linspace(0.0, 1.0, max(1, new_len), endpoint=False)
        samples = np.interp(x_new, x_old, samples).astype(np.float32)
    return samples


class JarvisAsrEngine:
    """Offline Mandarin + English speech recognizer powered by faster-whisper on RTX 4060 Ti."""

    def __init__(self, cfg: dict[str, Any]) -> None:
        asr_cfg = cfg.get("asr") or {}
        self.model_size = str(asr_cfg.get("model") or "small")
        self.req_device = str(asr_cfg.get("device") or "auto")
        self.req_compute = str(asr_cfg.get("compute_type") or "auto")
        self.beam_size = int(asr_cfg.get("beam_size") or 3)
        self.proxy = str(cfg.get("proxy") or "").strip() or None
        self._model: Any = None
        self._device_used = "unloaded"
        self._lock = threading.Lock()

    @property
    def device_used(self) -> str:
        return self._device_used

    def ensure_loaded(self) -> Any:
        if self._model is not None:
            return self._model
        with self._lock:
            if self._model is not None:
                return self._model
            _register_nvidia_dll_dirs()
            CACHE_MODELS_DIR.mkdir(parents=True, exist_ok=True)
            if self.proxy and not os.environ.get("HTTPS_PROXY"):
                os.environ["HTTP_PROXY"] = self.proxy
                os.environ["HTTPS_PROXY"] = self.proxy

            import ctranslate2
            from faster_whisper import WhisperModel

            cuda_ok = False
            try:
                cuda_ok = ctranslate2.get_cuda_device_count() > 0
            except Exception:
                cuda_ok = False

            attempts: list[tuple[str, str]] = []
            if self.req_device == "cuda" or (self.req_device == "auto" and cuda_ok):
                attempts.append(("cuda", "float16" if self.req_compute == "auto" else self.req_compute))
            attempts.append(("cpu", "int8"))

            last_err: Exception | None = None
            for dev, ctype in attempts:
                try:
                    t0 = time.perf_counter()
                    model = WhisperModel(
                        self.model_size,
                        device=dev,
                        compute_type=ctype,
                        download_root=str(CACHE_MODELS_DIR),
                    )
                    self._model = model
                    self._device_used = f"{dev}:{ctype}"
                    LOGGER.info("Loaded faster-whisper(%s) on %s in %.2fs", self.model_size, self._device_used, time.perf_counter() - t0)
                    return self._model
                except Exception as exc:
                    last_err = exc
                    LOGGER.warning("faster-whisper load failed on %s/%s: %s", dev, ctype, exc)
            raise RuntimeError(f"Failed to load WhisperModel: {last_err}")

    def transcribe_wav_bytes(self, wav_bytes: bytes) -> tuple[str, float]:
        if not wav_bytes or len(wav_bytes) < 512:
            return "", 0.0
        audio = _decode_wav_to_16k_float32(wav_bytes)
        if audio.size < 1600:
            return "", 0.0
        model = self.ensure_loaded()
        t0 = time.perf_counter()
        try:
            segments, _info = model.transcribe(
                audio,
                language="zh",
                beam_size=self.beam_size,
                vad_filter=True,
                initial_prompt="以下是普通话语音指令，涉及贾维斯、窗口、汇报、详细汇报、备忘录、下一步、继续、新开任务。",
            )
            text = "".join(seg.text for seg in segments).strip()
        except Exception as exc:
            err_l = str(exc).lower()
            if self._device_used.startswith("cuda") and any(k in err_l for k in ("cuda", "cudnn", "cublas", "library")):
                LOGGER.warning("CUDA inference failed (%s), switching ASR cleanly to CPU int8", exc)
                from faster_whisper import WhisperModel

                with self._lock:
                    self._model = WhisperModel(
                        self.model_size,
                        device="cpu",
                        compute_type="int8",
                        download_root=str(CACHE_MODELS_DIR),
                    )
                    self._device_used = "cpu:int8"
                segments, _info = self._model.transcribe(
                    audio,
                    language="zh",
                    beam_size=self.beam_size,
                    vad_filter=True,
                )
                text = "".join(seg.text for seg in segments).strip()
            else:
                raise
        return text, time.perf_counter() - t0
