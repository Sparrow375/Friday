"""
Ingest false-positive wake-word trigger clips (`fp_trigger_*.wav`) and continuous
college ambient noise clips (`bg_*.wav`) captured by Option B on the phone into
Project Friday's wake-word training dataset (`dataset/pendant_wakeword/negative`
and `dataset/raw_recordings`).

Usage:
  1. Pull captured WAVs from your Galaxy S24:
     adb pull /sdcard/Android/data/com.friday.assistant/files/false_positives dataset/college_capture
  2. Run ingestion:
     py -3.14 scripts/ingest_false_positives.py --input dataset/college_capture
  3. Retrain wake-word CNN:
     py -3.14 scripts/train_pendant_wakeword.py
"""

from __future__ import annotations

import argparse
import shutil
import wave
from pathlib import Path
import numpy as np

SAMPLE_RATE = 16000
TARGET_SAMPLES = 24000  # 1.5s model window


def read_wav_mono16(path: Path) -> np.ndarray:
    with wave.open(str(path), "rb") as wf:
        if wf.getnchannels() != 1 or wf.getsampwidth() != 2 or wf.getframerate() != SAMPLE_RATE:
            raise ValueError(
                f"{path.name}: expected 1ch 16-bit {SAMPLE_RATE}Hz, got "
                f"{wf.getnchannels()}ch {wf.getsampwidth() * 8}-bit {wf.getframerate()}Hz"
            )
        raw = wf.readframes(wf.getnframes())
    return np.frombuffer(raw, dtype=np.int16)


def write_wav_mono16(path: Path, samples: np.ndarray) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    pcm = np.clip(samples, -32768, 32767).astype(np.int16)
    with wave.open(str(path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(SAMPLE_RATE)
        wf.writeframes(pcm.tobytes())


def ingest(input_dir: Path, neg_dir: Path, bg_out_dir: Path) -> tuple[int, int]:
    neg_dir.mkdir(parents=True, exist_ok=True)
    bg_out_dir.mkdir(parents=True, exist_ok=True)

    fp_clips = 0
    bg_clips = 0

    for wav_path in sorted(input_dir.rglob("*.wav")):
        name = wav_path.name
        try:
            audio = read_wav_mono16(wav_path)
        except Exception as exc:
            print(f"[SKIP] {name}: {exc}")
            continue

        if len(audio) < TARGET_SAMPLES // 2:
            continue

        if name.startswith("fp_trigger_"):
            stem = wav_path.stem
            if len(audio) <= TARGET_SAMPLES:
                padded = np.zeros(TARGET_SAMPLES, dtype=np.int16)
                padded[: len(audio)] = audio
                write_wav_mono16(neg_dir / f"fp_college_{stem}.wav", padded)
                fp_clips += 1
            else:
                # 2.0s window -> save start, center, and end 1.5s hard-negative views
                max_start = len(audio) - TARGET_SAMPLES
                offsets = sorted({0, max_start // 2, max_start})
                for idx, off in enumerate(offsets):
                    slice_pcm = audio[off : off + TARGET_SAMPLES]
                    write_wav_mono16(neg_dir / f"fp_college_{stem}_v{idx}.wav", slice_pcm)
                    fp_clips += 1
        elif name.startswith("bg_"):
            # Preserve full background file for noise-mixing, plus two 1.5s negative slices
            shutil.copy2(wav_path, bg_out_dir / f"college_{name}")
            bg_clips += 1
            if len(audio) >= TARGET_SAMPLES:
                step = max(TARGET_SAMPLES, len(audio) // 3)
                for idx, start in enumerate(range(0, len(audio) - TARGET_SAMPLES + 1, step)):
                    write_wav_mono16(
                        neg_dir / f"bg_college_{wav_path.stem}_{idx}.wav",
                        audio[start : start + TARGET_SAMPLES],
                    )
                    fp_clips += 1

    return fp_clips, bg_clips


def main() -> None:
    parser = argparse.ArgumentParser(description="Ingest phone false-positive & background WAVs.")
    parser.add_argument(
        "--input",
        type=Path,
        default=Path("dataset/college_capture"),
        help="Directory containing fp_trigger_*.wav and bg_*.wav files pulled from phone",
    )
    parser.add_argument(
        "--neg-dir",
        type=Path,
        default=Path("dataset/pendant_wakeword/negative"),
        help="Target negative training dataset directory",
    )
    parser.add_argument(
        "--bg-dir",
        type=Path,
        default=Path("dataset/raw_recordings"),
        help="Target raw ambient background directory",
    )
    args = parser.parse_args()

    if not args.input.exists():
        raise SystemExit(f"Input directory not found: {args.input}")

    fp_count, bg_count = ingest(args.input, args.neg_dir, args.bg_dir)
    print(f"Ingestion complete: {fp_count} hard-negative 1.5s slices -> {args.neg_dir}, {bg_count} background recordings -> {args.bg_dir}")


if __name__ == "__main__":
    main()
