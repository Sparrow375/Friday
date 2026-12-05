"""
Prepare clean, zero-leakage Dec 05 training and hold-out directories from
`dataset/college_capture_dec05/`:
  - `dataset/dec05_processed/train_fp/`   (first 60 false triggers -> 1.5s negative slices)
  - `dataset/dec05_processed/holdout_fp/` (last 13 UNSEEN false triggers -> full 2.0s clips)
  - `dataset/dec05_processed/train_bg/`   (chronological first 80% of 15s ambient clips)
  - `dataset/dec05_processed/holdout_bg/` (chronological last 20% of 15s ambient clips, after 2-clip gap)
"""

from __future__ import annotations

import shutil
import wave
from pathlib import Path
import numpy as np

SAMPLE_RATE = 16000
TARGET_SAMPLES = 24000  # 1.5s

SRC_DIR = Path("dataset/college_capture_dec05")
OUT_ROOT = Path("dataset/dec05_processed")


def read_wav(path: Path) -> np.ndarray:
    with wave.open(str(path), "rb") as wf:
        return np.frombuffer(wf.readframes(wf.getnframes()), dtype=np.int16)


def write_wav(path: Path, pcm: np.ndarray) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(SAMPLE_RATE)
        wf.writeframes(pcm.astype(np.int16).tobytes())


def main() -> None:
    if OUT_ROOT.exists():
        shutil.rmtree(OUT_ROOT)

    train_fp_dir = OUT_ROOT / "train_fp"
    holdout_fp_dir = OUT_ROOT / "holdout_fp"
    train_bg_dir = OUT_ROOT / "train_bg"
    holdout_bg_dir = OUT_ROOT / "holdout_bg"
    for d in (train_fp_dir, holdout_fp_dir, train_bg_dir, holdout_bg_dir):
        d.mkdir(parents=True, exist_ok=True)

    fps = sorted(SRC_DIR.glob("fp_trigger_20261205_*.wav"))
    bgs = sorted(SRC_DIR.glob("bg_20261205_*.wav"))

    # 1. Chronological 82% / 18% split on 73 false triggers (60 train / 13 strictly unseen hold-out)
    fp_split = max(1, int(len(fps) * 0.82))
    train_fp_count = 0
    for p in fps[:fp_split]:
        pcm = read_wav(p)
        if len(pcm) <= TARGET_SAMPLES:
            padded = np.zeros(TARGET_SAMPLES, dtype=np.int16)
            padded[: len(pcm)] = pcm
            write_wav(train_fp_dir / f"dec05_{p.stem}_v0.wav", padded)
            train_fp_count += 1
        else:
            max_st = len(pcm) - TARGET_SAMPLES
            for idx, st in enumerate(sorted({0, max_st // 2, max_st})):
                write_wav(train_fp_dir / f"dec05_{p.stem}_v{idx}.wav", pcm[st : st + TARGET_SAMPLES])
                train_fp_count += 1

    for p in fps[fp_split:]:
        shutil.copy2(p, holdout_fp_dir / p.name)

    # 2. Chronological 80% / 20% split on 6h ambient clips with a 2-clip isolation buffer
    bg_cut = max(1, int(len(bgs) * 0.80))
    gap = 2
    for p in bgs[: max(1, bg_cut - gap)]:
        shutil.copy2(p, train_bg_dir / p.name)
    for p in bgs[bg_cut:]:
        shutil.copy2(p, holdout_bg_dir / p.name)

    print(
        f"Dec 05 split ready -> train_fp: {len(fps[:fp_split])} triggers ({train_fp_count} 1.5s slices), "
        f"holdout_fp: {len(fps[fp_split:])} unseen triggers | "
        f"train_bg: {len(list(train_bg_dir.glob('*.wav')))} clips, "
        f"holdout_bg: {len(list(holdout_bg_dir.glob('*.wav')))} clips"
    )


if __name__ == "__main__":
    main()
