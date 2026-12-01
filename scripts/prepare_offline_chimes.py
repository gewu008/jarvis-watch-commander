from __future__ import annotations

import asyncio
import sys
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE_DIR))

from server.config import load_settings
from server.tts_engine import JarvisTtsEngine


async def main() -> None:
    cfg, _ = load_settings()
    raw_dir = BASE_DIR / "watch-app" / "app" / "src" / "main" / "res" / "raw"
    raw_dir.mkdir(parents=True, exist_ok=True)
    tts = JarvisTtsEngine(BASE_DIR / "cache" / "tts", cfg)

    ok_count = 0
    for hour in range(24):
        target = raw_dir / f"chime_{hour:02d}.mp3"
        out = await tts.synthesize_hourly_mp3(hour, target)
        sz = out.stat().st_size if out.is_file() else 0
        if sz <= 2048:
            raise RuntimeError(f"chime_{hour:02d}.mp3 size invalid: {sz}")
        ok_count += 1
        print(f"Prepared {out.name}: {sz} bytes")
    print(f"ALL {ok_count}/24 hourly Jarvis MP3 chimes ready in {raw_dir}")


if __name__ == "__main__":
    asyncio.run(main())
